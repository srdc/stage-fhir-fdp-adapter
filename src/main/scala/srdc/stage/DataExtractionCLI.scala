package srdc.stage

import io.onfhir.spark.{FhirApiSource, FhirPagination, FhirPaginationMethods, SparkOnFhir}
import org.apache.spark.sql.{DataFrame, SparkSession}
import srdc.stage.config.{AppConfig, CommandLineArgumentParser}
import org.slf4j.{Logger, LoggerFactory}
import srdc.stage.jobs.{AbacusObservationExtraction, AbacusSurveyExtraction, BaseExtraction, BundleExtraction, FullExtraction, ObservationExtraction, SurveyExtraction}
import srdc.stage.rdf.{DatasetStats, MetadataUserInput, MetadataWriter, SharedMetadata}

/**
 * Factory object responsible for bootstrapping the application.
 *
 * It handles:
 * 1. CLI Argument Parsing (using scopt).
 * 2. Spark Session Initialization.
 * 3. FHIR Connector Setup.
 * 4. Multi-Job Orchestration (Two-Pass extraction and FDP state sharing).
 */
object DataExtractionCLI {

  private val logger: Logger = LoggerFactory.getLogger(getClass)

  /**
   * The main entry point for the Healthy Aging Analytics Tool.
   *
   * @param args Command line arguments passed to the application.
   */
  def main(args: Array[String]): Unit = {
    CommandLineArgumentParser.parse(AppConfig.load(), args) match {
      case Some(config) => runJob(config)
      case _ => System.exit(1)
    }
  }

  /**
   * Sets up the Spark environment and executes the requested ETL jobs.
   *
   * @param config The fully populated application configuration object.
   */
  private def runJob(config: AppConfig): Unit = {
    val jobs = config.jobType.split(",").map(_.trim.toLowerCase).filter(_.nonEmpty)
    logger.info(s"Initiating extraction pipelines for ${jobs.length} module(s): ${jobs.mkString(", ").toUpperCase}")

    val (bundleJobs, sparkJobs) = jobs.partition(_ == "bundle")

    val exportBundle = bundleJobs.nonEmpty || config.exportFhirBundles
    if (exportBundle) {
      if (config.fhirServer == null || config.fhirServer.trim.isEmpty) {
        logger.error("FHIR bundle export requires a FHIR server. Set --server or fhirServer in application.conf " +
          "(triggered by the 'bundle' job or exportFhirBundles).")
        System.exit(1)
      }
      val path = BundleExtraction.run(config)
      logger.info(s"--- Bundle extraction complete: $path ---")
      if (sparkJobs.isEmpty) System.exit(0)
    }

    // No spark initialization when no FHIR server is provided
    if (config.fhirServer == null || config.fhirServer.trim.isEmpty) {
      runJobsWithoutFhir(config, sparkJobs)
      System.exit(0)
    }

    if (sparkJobs.isEmpty) {
      logger.error("A FHIR server is configured but no job type was given. " +
        "Pass --job (or set jobType in application.conf) with one or more of: survey, observation, " +
        "abacus_survey, abacus_observation, full, bundle.")
      System.exit(1)
    }

    implicit val spark: SparkSession = SparkSession.builder()
      .appName(s"healthy-aging-${config.jobType.replace(",", "-")}")
      .master("local[*]")
      .getOrCreate()

    val fhirApiSource =
      FhirApiSource(config.fhirServer, pagination = Some(FhirPagination(FhirPaginationMethods.CURSOR_BASED, "_searchafter")))
        .withNumOfRecordsPerPage(1000)

    logger.info("Initializing with FHIR server: {} ({})", config.fhirServer, config.fhirVersion)

    implicit val sparkOnFhir: SparkOnFhir =
      SparkOnFhir(config.fhirVersion).fromFhirServer(
        if (config.authEnabled) {
          if (config.token.nonEmpty) {
            logger.info("Initializing fixed token authentication...")
            fhirApiSource.withFixedBearerTokenAuthentication(config.token.get)
          } else if (config.tokenEndpoint.nonEmpty) {
            logger.info("Initializing bearer token authentication for client {}...", config.clientId.get)
            fhirApiSource.withBearerTokenAuthentication(
              config.tokenEndpoint.get,
              config.clientId.getOrElse(throw new Error("Token endpoint should be configured.")),
              config.clientSecret.getOrElse(throw new Error("Token endpoint should be configured.")),
              config.scope.getOrElse(List.empty):_*
            )
          } else {
            throw new Error("Either token or tokenEndpoint (with clientId, clientSecret) should be provided.")
          }
        } else fhirApiSource
      )

    // Catalog and organisation registry are entered once and reused by every subsequent job.
    var shared: Option[SharedMetadata] = None
    val extractions = sparkJobs.flatMap { jobName =>
      logger.info(s"Extracting features from FHIR for module: $jobName")
      val jobMetadata = MetadataUserInput.load(config, jobName, shared)
      if (shared.isEmpty) shared = Some(SharedMetadata(jobMetadata.catalog, jobMetadata.organizations))
      val jobObject: Option[BaseExtraction] = jobName match {
        case "survey" => Some(SurveyExtraction)
        case "observation" => Some(ObservationExtraction)
        case "abacus_survey" => Some(AbacusSurveyExtraction)
        case "abacus_observation" => Some(AbacusObservationExtraction)
        case "full" => Some(FullExtraction)
        case unknown =>
          logger.warn(s"Unknown module skipped: $unknown")
          None
      }
      // A job publishes one dataset, or several (abacus_observation: one per observation category),
      // each with its own output folder and metadata.
      jobObject.toSeq.flatMap { job =>
        job.extractDatasets(config, jobMetadata).map { case (dataDf, stats, subFolder, datasetMetadata) =>
          (job, (dataDf, stats, subFolder), datasetMetadata)
        }
      }
    }

    if (extractions.isEmpty) {
      logger.error("No valid modules to execute. Exiting.")
      spark.stop()
      System.exit(1)
    }

    exportExtractions(config, extractions.toSeq)

    spark.stop()
    System.exit(0)
  }

  private[stage] def exportExtractions(config: AppConfig,
                                       extractions: Seq[(BaseExtraction, (DataFrame, DatasetStats, String), MetadataUserInput)]): Unit = {
    val allJobStats = extractions.map(_._2._2).toSeq
    val globalStats = DatasetStats.mergeGlobal(allJobStats)

    logger.info("Proceeding to metadata generation and FDP validation...")
    var currentCatalogUri: Option[String] = None

    // A job publishing several data dictionaries (abacus_*: one per observation category / questionnaire) gets one
    // Dataset and Distribution: its first part creates them with the job's totals, every further part attaches its
    // CSVW to that Dataset. With an existing Dataset given, every part attaches to it.
    var currentJob: Option[BaseExtraction] = None
    var jobDatasetUri: Option[String] = None

    extractions.foreach { case (jobObject, (dataDf, jobStats, subFolder), jobMetadata) =>
      logger.info(s"--- Finalizing and Validating Module: $subFolder ---")

      val jobParts = extractions.filter(_._1 eq jobObject).map(_._2._2).toSeq
      val firstOfJob = !currentJob.exists(_ eq jobObject)
      val severalParts = jobParts.size > 1 && !jobMetadata.dataset.existing.contains(true)

      val (partMetadata, partStats) =
        if (!severalParts) (jobMetadata, jobStats)
        else if (firstOfJob) {
          val totals = DatasetStats.mergeGlobal(jobParts)
          (jobMetadata, jobStats.copy(recordCount = totals.recordCount, uniquePatients = totals.uniquePatients,
            minAge = totals.minAge, maxAge = totals.maxAge, startDate = totals.startDate, endDate = totals.endDate,
            codingSystems = totals.codingSystems))
        } else {
          (jobMetadata.copy(dataset = jobMetadata.dataset.copy(existing = Some(true), uri = jobDatasetUri)), jobStats)
        }

      val catalogUri = jobObject.exportResultsWithState(
        config,
        partMetadata,
        dataDf,
        partStats,
        globalStats,
        subFolder,
        currentCatalogUri
      )

      if (firstOfJob) {
        currentJob = Some(jobObject)
        jobDatasetUri = MetadataWriter.lastDatasetUri
      }
      currentCatalogUri = Some(catalogUri)
    }
  }

  /**
   * Build RDF contents only form the resource excel when no FHIR server is present.
   *
   * @param config Application configuration
   * @param jobs The parsed list of job names
   */
  private def runJobsWithoutFhir(config: AppConfig, jobs: Array[String]): Unit = {
    logger.info("No FHIR server configured - running metadata-only pipeline (CSVW will be built from the Excel Data Dictionary).")

    // Without a FHIR server no extraction module ever runs: the job name only
    val namedJobs = jobs.map(_.trim).filter(_.nonEmpty)
    val effectiveJobs = if (namedJobs.isEmpty) Array("") else namedJobs

    var shared: Option[SharedMetadata] = None
    var currentCatalogUri: Option[String] = None

    effectiveJobs.foreach { jobName =>
      val jobLabel = if (jobName.isEmpty) "metadata" else jobName
      logger.info(s"--- Finalizing and Validating Module (no-FHIR): $jobLabel ---")
      val jobMetadata = MetadataUserInput.load(config, jobName, shared)
      if (shared.isEmpty) shared = Some(SharedMetadata(jobMetadata.catalog, jobMetadata.organizations))

      val jobObject: BaseExtraction = jobName match {
        case "survey"      => SurveyExtraction
        case "observation" => ObservationExtraction
        case "abacus_survey" => AbacusSurveyExtraction
        case "abacus_observation" => AbacusObservationExtraction
        // "" = generic metadata-only pass; all modules behave identically
        // without FHIR (exportResultsNoFhir is shared), so any object works.
        case "full" | ""   => FullExtraction
        case unknown =>
          logger.warn(s"Unknown module skipped: $unknown")
          null
      }
      if (jobObject != null) {
        val catalogUri = jobObject.exportResultsNoFhir(config, jobMetadata, jobLabel, currentCatalogUri)
        currentCatalogUri = Some(catalogUri)
      }
    }
  }
}