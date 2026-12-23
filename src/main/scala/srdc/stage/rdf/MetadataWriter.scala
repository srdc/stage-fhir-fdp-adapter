package srdc.stage.rdf

import srdc.stage.client.FdpClient
import org.apache.jena.rdf.model.{Model, ModelFactory, Resource}
import org.apache.jena.vocabulary.{DCAT, DCTerms, RDF, RDFS, SKOS, VCARD4, XSD}
import org.apache.jena.datatypes.xsd.XSDDatatype
import org.apache.jena.sparql.vocabulary.FOAF
import org.slf4j.LoggerFactory
import srdc.stage.util.RdfUtils
import srdc.stage.vocab.{ADMS, CPOV, CSVW, DCATAP, DPV, DQV, GEODCATAP, HealthDCATAP, HealthDataEuNal, OA, PROV}

import java.nio.file.{Files, Paths}
import java.util.UUID
import scala.collection.mutable

/**
 * Encapsulates statistical information extracted from the dataset.
 *
 * @param recordCount    Total number of records (rows) in the final dataset.
 * @param uniquePatients Count of unique individuals (patients) in the dataset.
 * @param minAge         Minimum age of patients found in the cohort.
 * @param maxAge         Maximum age of patients found in the cohort.
 * @param columns        Array of column name and type pairs, used for CSVW schema generation.
 * @param vocabularies   Map of question/variable IDs to their code-display value pairs (for SKOS).
 * @param columnToVocabId Map bridging CSV column names to their short vocabulary identifiers.
 * @param startDate      Dynamically extracted earliest date from the dataset entries.
 * @param endDate        Dynamically extracted latest date from the dataset entries.
 * @param codingSystems  Dynamically extracted list of unique coding systems found in the dataset.
 */
case class DatasetStats(
                         recordCount: Long,
                         uniquePatients: Long,
                         minAge: Int,
                         maxAge: Int,
                         columns: Array[(String, String)],
                         vocabularies: Map[String, Map[String, String]] = Map.empty,
                         columnToVocabId: Map[String, String] = Map.empty,
                         startDate: Option[String] = None,
                         endDate: Option[String] = None,
                         codingSystems: Seq[String] = Seq.empty,
                         // Descriptions for the dataset's own columns; columns without one get a generic text.
                         columnDescriptions: Map[String, String] = Map.empty,
                         // Extra CSVW tables, one per questionnaire / observation type (abacus_* jobs).
                         dictionaries: Seq[CodeDictionary] = Seq.empty,
                         // CSVW TableGroup title; "Cohort Data Schema" when not set (abacus_* jobs name it after the dataset).
                         csvwTitle: Option[String] = None,
                         // csvw:url of the CSVW's table; the distribution's access URL when not set.
                         csvwUrl: Option[String] = None,
                         // Per-column CSVW title, datatype, unit and concept.
                         columnInfo: Map[String, ColumnInfo] = Map.empty
                       )

case class ColumnInfo(title: String, datatype: String, unit: Option[String] = None, propertyUrl: Option[String] = None)

/**
 * One questionnaire or observation type: a CSVW table whose columns are the codes that can appear in the
 * dataset's code column (question_code / observation_code).
 */
case class CodeDictionary(title: String, description: String, entries: Seq[DictionaryEntry])

/** One code of a CodeDictionary, written as a CSVW column. valueSetId names a key of DatasetStats.vocabularies. */
case class DictionaryEntry(
                            code: String,
                            title: String,
                            description: String,
                            datatype: String,
                            unit: Option[String] = None,
                            propertyUrl: Option[String] = None,
                            valueSetId: Option[String] = None
                          )

object DatasetStats {
  def mergeGlobal(statsList: Seq[DatasetStats]): DatasetStats = {
    if (statsList.isEmpty) return DatasetStats(0, 0, 0, 0, Array.empty)

    def minDate(d1: Option[String], d2: Option[String]): Option[String] =
      (d1 ++ d2).reduceOption((a, b) => if (a < b) a else b)

    def maxDate(d1: Option[String], d2: Option[String]): Option[String] =
      (d1 ++ d2).reduceOption((a, b) => if (a > b) a else b)

    DatasetStats(
      recordCount = statsList.map(_.recordCount).sum,
      uniquePatients = statsList.map(_.uniquePatients).max,
      minAge = statsList.map(_.minAge).filter(_ > 0).reduceOption(_ min _).getOrElse(0),
      maxAge = statsList.map(_.maxAge).max,
      columns = Array.empty,
      vocabularies = Map.empty,
      columnToVocabId = Map.empty,
      startDate = statsList.map(_.startDate).reduceLeftOption(minDate).flatten,
      endDate = statsList.map(_.endDate).reduceLeftOption(maxDate).flatten,
      codingSystems = statsList.flatMap(_.codingSystems).distinct
    )
  }
}

/**
 * Handles the generation and publication of FAIR Data Point (FDP) metadata.
 *
 * This object is responsible for:
 * 1. Creating RDF models (Catalog, Dataset, Distribution, CSVW, SKOS) using Apache Jena.
 * 2. Orchestrating the publication workflow: Creating a Catalog first, obtaining its ID,
 * and using it to link the subsequent Dataset and Distribution.
 * 3. Persisting the generated Turtle (TTL) files to the local file system.
 */
object MetadataWriter {

  /** URI of the Dataset the last exportResults call created or attached to (jobs publishing several CSVWs). */
  @volatile var lastDatasetUri: Option[String] = None

  private val logger = LoggerFactory.getLogger(getClass)

  private val DEFAULT_VOCAB_BASE = "http://stage-healthyageing.eu/fdp/vocab"

  private val FREQUENCY_AUTHORITY_NS = "http://publications.europa.eu/resource/authority/frequency/"

  /** ISO-8601 duration with at least one designator in the date or time part. */
  private val ISO_DURATION_PATTERN = "^P(?!$)(\\d+Y)?(\\d+M)?(\\d+W)?(\\d+D)?(T(?!$)(\\d+H)?(\\d+M)?(\\d+S)?)?$"

  /** Common repetition periods mapped to EU Publications Office frequency authority codes. */
  private val DURATION_TO_EU_FREQUENCY = Map(
    "P1D" -> "DAILY",
    "P1W" -> "WEEKLY", "P7D" -> "WEEKLY",
    "P2W" -> "BIWEEKLY", "P14D" -> "BIWEEKLY",
    "P1M" -> "MONTHLY",
    "P2M" -> "BIMONTHLY",
    "P3M" -> "QUARTERLY",
    "P6M" -> "ANNUAL_2",
    "P1Y" -> "ANNUAL", "P12M" -> "ANNUAL",
    "P2Y" -> "BIENNIAL",
    "P3Y" -> "TRIENNIAL",
    "P5Y" -> "QUINQUENNIAL",
    "P10Y" -> "DECENNIAL"
  )
  private val ELI_NS = "http://data.europa.eu/eli/ontology#"
  private val DQV_NS = "http://www.w3.org/ns/dqv#"
  private val ADMS_LICENCE_TYPE_NS = "http://purl.org/adms/licencetype/"
  private val ADMS_LICENCE_TYPE_SCHEME = "http://purl.org/adms/licencetype/1.0"
  private val OWL_NS = "http://www.w3.org/2002/07/owl#"

  private val IANA_MEDIA_TYPES_BASE = "https://www.iana.org/assignments/media-types/"
  private val IanaMediaTypeIri = "^http.*://www\\.iana\\.org/assignments/media-types/.+".r
  private val BareMediaType = "^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*$".r

  private def ianaMediaType(value: String, field: String): String = {
    val given = value.trim
    val iri = if (BareMediaType.pattern.matcher(given).matches()) IANA_MEDIA_TYPES_BASE + given else given
    if (IanaMediaTypeIri.findFirstIn(iri).isEmpty)
      logger.warn("{}: '{}' is not an IANA media type (https://www.iana.org/assignments/media-types/...); " +
        "HealthDCAT-AP R9 reports this as a warning. Correct the value in the input.", field, value)
    iri
  }

  private val MEDIA_TYPE_EXTENT = "http://purl.org/dc/terms/MediaTypeOrExtent"
  private val MEDIA_TYPE = "http://purl.org/dc/terms/MediaType"
  private val LEGAL_RESOURCE = "http://data.europa.eu/eli/ontology#LegalResource"
  private val ODRL_NS = "http://www.w3.org/ns/odrl/2/"
  private val DATASET_TYPE_STATISTICAL = "http://publications.europa.eu/resource/authority/dataset-type/STATISTICAL"
  private val DATA_THEME_HEALTH = "http://publications.europa.eu/resource/authority/data-theme/HEAL"

  /**
   * Initializes a new Apache Jena RDF Model with standard prefixes pre-registered.
   *
   * @return An empty Jena Model with DCAT, DCTerms, SKOS, HealthDCAT-AP, and other prefixes set.
   */
  private def createModel(): Model = {
    val m = ModelFactory.createDefaultModel()
    m.setNsPrefix("dcat", DCAT.NS)
    m.setNsPrefix("dct", DCTerms.NS)
    m.setNsPrefix("foaf", FOAF.NS)
    m.setNsPrefix("healthdcatap", HealthDCATAP.NS)
    m.setNsPrefix("dcatap", DCATAP.NS)
    m.setNsPrefix("csvw", CSVW.NS)
    m.setNsPrefix("dpv", DPV.NS)
    m.setNsPrefix("prov", PROV.NS)
    m.setNsPrefix("skos", SKOS.getURI)
    m.setNsPrefix("xsd", XSD.NS)
    m.setNsPrefix("vcard", VCARD4.NS)
    m.setNsPrefix("adms", ADMS.NS)
    m.setNsPrefix("eli", ELI_NS)
    m.setNsPrefix("dqv", DQV_NS)
    m.setNsPrefix("owl", OWL_NS)
    m.setNsPrefix("oa", OA.NS)
    m.setNsPrefix("geodcatap", GEODCATAP.NS)
    m.setNsPrefix("cv", CPOV.NS)
    m.setNsPrefix("odrl", ODRL_NS)
    m
  }

  /**
   * Helper to create the main Subject resource for an RDF model.
   * If the URI is empty or null, it creates a resource with a relative URI ("<>").
   *
   * @param m   The Jena Model.
   * @param uri The URI string (or empty string).
   * @return The created Resource.
   */
  private def createSubject(m: Model, uri: String): Resource = {
    if (uri == null || uri.trim.isEmpty) m.createResource("") else m.createResource(uri)
  }

  private def isAbsoluteIri(value: String): Boolean =
    value.trim.matches("^[A-Za-z][A-Za-z0-9+.\\-]*:.*")

  /**
   * Prevents invalid URI characters (like spaces) from breaking the Turtle Parser.
   * @param m      The Jena Model.
   * @param uriStr The raw URI string to sanitize.
   * @return The sanitized Jena Resource.
   */
  private def safeRes(m: Model, uriStr: String): Resource = {
    val cleaned = uriStr.trim.replaceAll("\\s+", "%20").replaceAll("[<>\"{}|\\\\^`]", "")
    if (!isAbsoluteIri(cleaned)) {
      logger.warn("'{}' is not an absolute IRI and will be resolved relative to the output file.", uriStr)
    }
    m.createResource(cleaned)
  }

  /**
   * A single applicableLegislation cell may carry more than one legal resource
   */
  private def legalResourceValues(raw: String): Seq[String] =
    raw.split("[;\\n]").map(_.trim).filter(_.nonEmpty).toSeq

  private def addLegalResources(m: Model, subject: Resource, raw: String): Unit =
    legalResourceValues(raw).foreach(al =>
      subject.addProperty(DCATAP.applicableLegislation,
        safeRes(m, al).addProperty(RDF.`type`, m.createResource(LEGAL_RESOURCE))))

  /**
   * Nal Concepts re-added for R9
   */
  private def nalConcept(m: Model, value: String, scheme: String, rdfType: Resource): Resource =
    safeRes(m, value)
      .addProperty(RDF.`type`, rdfType)
      .addProperty(SKOS.inScheme, m.createResource(scheme).addProperty(RDF.`type`, SKOS.ConceptScheme))

  /**
   * Emits agents (publishers, creators, HDABs, attribution agents, rights holders) into a single model.
   *
   * Organisations resolve to a **named node** carrying a stable IRI, so every reference within the graph
   * collapses onto one entity; anything not backed by an organisation keeps the historical blank node.
   *
   * @param m  The model the agents are emitted into.
   * @param registry The organisation registry resolved from the metadata input.
   */
  private class AgentEmitter(m: Model, registry: OrganizationRegistry) {

    private val cache = mutable.Map.empty[String, Resource]

    /**
     * @param agent          The agent to emit.
     * @param extraTypes     Additional rdf:type values (e.g. the HDAB class).
     * @param requireContact Force a cv:contactPoint even when no page/email is known
     *                       Publisher, HDAB and Custodian all take it at cardinality 1 in R9.
     */
    def emit(agent: AgentDescription, extraTypes: Seq[Resource] = Seq.empty, requireContact: Boolean = false): Resource = {
      val key = agent.iri.map(_.trim).filter(_.nonEmpty).getOrElse("")
      val node = if (key.nonEmpty) cache.getOrElseUpdate(key, build(agent)) else build(agent)

      extraTypes.foreach(t => node.addProperty(RDF.`type`, t))

      if (requireContact && !node.hasProperty(CPOV.contactPoint)) {
        node.addProperty(CPOV.contactPoint, m.createResource().addProperty(RDF.`type`, CPOV.ContactPoint))
      }
      node
    }

    /** Resolves an organisation reference. Unknown references are a configuration error. */
    def resolve(ref: Option[String], field: String): Option[AgentDescription] = ref.map { r =>
      registry.resolve(r).getOrElse(throw new IllegalArgumentException(
        s"$field refers to organisation '$r', which is not defined. Known ids: ${registry.ids.mkString(", ")}."
      ))
    }

    /**
     * Resolves a data dictionary agent (dataOwner / responsible). These columns come from the
     * cohort's own dictionary rather than the metadata sheets, so a name that matches no
     * organisation is kept as a plain named agent instead of failing the run.
     */
    def resolveDictionaryAgent(name: String): AgentDescription =
      registry.resolve(name).getOrElse(AgentDescription.literal(name))

    private def build(agent: AgentDescription): Resource = {
      val node = agent.iri.map(uri => safeRes(m, uri)).getOrElse(m.createResource())
      node.addProperty(RDF.`type`, FOAF.Agent)
      node.addProperty(FOAF.name, agent.name)
      // Type guard against nonsensical values
      agent.`type`.map(_.trim).filter(_.nonEmpty).foreach { t =>
        if (isAbsoluteIri(t)) node.addProperty(DCTerms.`type`, safeRes(m, t))
        else logger.warn("Organization '{}' has dct:type '{}', which is not an absolute IRI; omitted.", agent.name, t)
      }
      agent.note.foreach(n => node.addProperty(DCTerms.description, n))
      // Skipped when the homepage IS the agent's own IRI (a common case, since a homepage is a
      // reasonable canonical IRI). Emitting it would type the organisation as a foaf:Document and
      // leave a self-referential foaf:homepage.
      agent.homepage.foreach { h =>
        val page = safeRes(m, h)
        if (page != node) {
          page.addProperty(RDF.`type`, FOAF.Document)
          node.addProperty(FOAF.homepage, page)
        }
      }

      agent.identifiers.map(_.trim).filter(_.nonEmpty).foreach { id =>
        node.addProperty(DCTerms.identifier, id)
        // Dereferenceable identifiers double as owl:sameAs links, so a minted IRI stays joinable
        // with the organisation's ROR / Wikidata entity.
        if (id.contains("://")) node.addProperty(m.createProperty(OWL_NS + "sameAs"), safeRes(m, id))
      }

      // Agents carry a CPOV contact only. R9 asks for no vCard contact on any agent
      if (agent.contactPoint.page.isDefined || agent.contactPoint.email.isDefined) {
        val cpovContact = m.createResource().addProperty(RDF.`type`, CPOV.ContactPoint)
        agent.contactPoint.email.foreach(e => cpovContact.addProperty(CPOV.email, m.createLiteral(e)))
        agent.contactPoint.page.foreach(p => cpovContact.addProperty(CPOV.contactPage, safeRes(m, p)))
        node.addProperty(CPOV.contactPoint, cpovContact)
      }
      node
    }
  }

  /**
   * Main orchestration method for exporting metadata.
   *
   * This method manages the lifecycle of metadata creation:
   * 1.  Catalog: Checks if an existing catalog should be used or a new one created globally.
   * 2.  Dataset: Creates the Dataset metadata linked to the Catalog.
   * 3.  Distribution: Creates the Distribution metadata linked to the Dataset.
   * 4.  Local Files: Generates CSVW schemas (engraved with SKOS vocabularies) locally.
   *
   * All generated models are also saved as Turtle (.ttl) files in the output directory.
   *
   * @param outputDir        The local directory path to output the TTL files.
   * @param fdpUrl           The FAIR Data Point URL.
   * @param fdpEmail         The authentication email for the FAIR Data Point.
   * @param fdpPassword      The authentication password for the FAIR Data Point.
   * @param meta             The configuration object containing metadata fields.
   * @param jobStats         The calculated job-specific statistics from the ETL pipeline.
   * @param globalStats      The aggregated global statistics across all executed jobs.
   * @param runMode          The mode the application is running in (JSON, Excel, or Browser).
   * @param sharedCatalogUri An optional URI to reuse an existing Catalog across multiple jobs.
   * @return The URI of the Catalog used or created.
   */
  def exportResults(outputDir: String, fdpUrl: String, fdpEmail: String, fdpPassword: String, meta: MetadataUserInput, jobStats: DatasetStats, globalStats: DatasetStats, runMode: String, sharedCatalogUri: Option[String] = None, isFhirConfigured: Boolean = true, vocabBase: String = DEFAULT_VOCAB_BASE, keepDrafts: Boolean = false): String = {
    logger.info("Starting Metadata Export...")

    val isFdpMode = fdpUrl.trim.nonEmpty && fdpEmail.trim.nonEmpty
    val outDir = Paths.get(outputDir)

    val registry = OrganizationRegistry(meta.organizations, vocabBase)
    if (registry.nonEmpty) {
      logger.info("Organisation registry active ({}): {}", registry.ids.size, registry.ids.mkString(", "))
    }

    if (isFdpMode) {
      logger.info("FDP Mode ACTIVE. Target: {}", fdpUrl)
    } else {
      logger.info("FDP Mode INACTIVE (Missing URL or Email). Switching to LOCAL FILE generation with auto-generated UUIDs.")
    }

    if (!Files.exists(outDir)) {
      logger.info("Creating output directory: {}", outputDir)
      Files.createDirectories(outDir)
    }

    // Existing dataset branch
    if (meta.dataset.existing.contains(true)) {
      val datasetUri = meta.dataset.uri.map(_.trim).filter(_.nonEmpty).getOrElse(
        throw new IllegalArgumentException("Dataset.uri is REQUIRED when Dataset.existing is true.")
      )
      if (isFdpMode && !datasetUri.startsWith(fdpUrl)) {
        throw new IllegalArgumentException(
          s"Dataset.uri '$datasetUri' does not belong to the target FDP '$fdpUrl'."
        )
      }
      logger.info("Existing Dataset mode: attaching a Data Dictionary to {}", datasetUri)
      lastDatasetUri = Some(datasetUri)

      val csvwSubject = if (isFdpMode) "" else s"urn:uuid:${UUID.randomUUID()}"
      val dictionaryModel = if (isFhirConfigured) {
        val model = createCsvwModel(jobStats, csvwSubject, datasetUri, vocabBase, meta.distribution.accessURL)
        if (jobStats.vocabularies.nonEmpty) model.add(createConceptSchemes(jobStats, vocabBase))
        model
      } else {
        val fields = meta.dataDictionary.getOrElse(List.empty)
        if (fields.isEmpty) {
          throw new IllegalArgumentException(
            "Existing Dataset mode needs variables: configure a FHIR server or fill the " +
              "'Data Dictionary' sheet. An empty CSVW is rejected by the FDP."
          )
        }
        createDictionaryModel(
          fields = fields,
          vocabularies = meta.dataDictionaryValueSets,
          subjectUri = csvwSubject,
          parentDatasetUri = datasetUri,
          vocabBase = vocabBase,
          registry = registry
        )
      }

      saveLocalFile(outputDir, "CSVW", dictionaryModel)

      if (isFdpMode) {
        val csvwUri = postToFdp(fdpUrl, fdpEmail, fdpPassword, "csvw", dictionaryModel)
        logger.info("CSVW created at: {}", csvwUri)
        publish(csvwUri, fdpEmail, fdpPassword, fdpUrl, keepDrafts)
        logger.info("Data Dictionary attached to existing Dataset {}", datasetUri)
      } else {
        logger.info("Data Dictionary written locally against Dataset {}", datasetUri)
      }

      return sharedCatalogUri.getOrElse("")
    }

    // 1. Catalog
    val finalCatalogUri: String = sharedCatalogUri.getOrElse {
      val configuredCatalogUri = meta.catalog.uri.getOrElse("")
      if (isFdpMode && meta.catalog.existing.contains(true) && configuredCatalogUri.startsWith(fdpUrl)) {
        logger.info("Using Existing Valid FDP Catalog URI: {}", configuredCatalogUri)
        configuredCatalogUri
      } else if (isFdpMode) {
        logger.info("Creating NEW Catalog on FDP...")
        val model = createCatalogModel(meta, globalStats, "", isFdpMode, fdpUrl, runMode, registry)
        val loc = postToFdp(fdpUrl, fdpEmail, fdpPassword, "catalog", model)
        logger.info("Catalog confirmed at: {}", loc)
        publish(loc, fdpEmail, fdpPassword, fdpUrl, keepDrafts)
        loc
      } else {
        val uri = if (meta.catalog.existing.contains(true) && configuredCatalogUri.trim.nonEmpty) configuredCatalogUri.trim else s"urn:uuid:${UUID.randomUUID()}"
        logger.info("Generating Local Catalog with URI: {}", uri)
        uri
      }
    }
    saveLocalFile(outputDir, "Catalog", createCatalogModel(meta, globalStats, finalCatalogUri, isFdpMode, fdpUrl, runMode, registry, linkToFdpRoot = false))

    val hasVariableDescription =
      if (isFhirConfigured) jobStats.columns.nonEmpty
      else meta.dataDictionary.exists(_.nonEmpty)
    val structuredData = meta.dataset.structuredData.getOrElse(hasVariableDescription)

    val initialCsvwUri = if (isFdpMode) "" else s"urn:uuid:${UUID.randomUUID()}"
    val localVariablesUri = if (isFdpMode) None else Some(initialCsvwUri).filter(_ => hasVariableDescription)

    val initialDistUri = if (isFdpMode) "" else s"urn:uuid:${UUID.randomUUID()}"
    val localDistributionUri = if (isFdpMode) None else Some(initialDistUri)

    // 2. Dataset (Uses Job-Specific Stats)
    val finalDatasetUri = if (isFdpMode) {
      logger.info("Creating NEW Dataset on FDP...")
      val datasetModel = createDatasetModel(meta, jobStats, finalCatalogUri, "", runMode, registry,
        variablesUri = None, structuredData = structuredData)
      val loc = postToFdp(fdpUrl, fdpEmail, fdpPassword, "dataset", datasetModel)
      logger.info("Dataset created at: {}", loc)
      publish(loc, fdpEmail, fdpPassword, fdpUrl, keepDrafts)
      loc
    } else {
      s"urn:uuid:${UUID.randomUUID()}"
    }
    saveLocalFile(outputDir, "Dataset", createDatasetModel(meta, jobStats, finalCatalogUri, finalDatasetUri,
      runMode, registry, variablesUri = localVariablesUri, structuredData = structuredData,
      distributionUri = localDistributionUri))

    lastDatasetUri = Some(finalDatasetUri)

    // 3. Main Distribution
    logger.info("Preparing Distribution (Linking to Parent Dataset: {})...", finalDatasetUri)
    val distModel = createDistributionModel(meta.distribution, finalDatasetUri, initialDistUri)
    saveLocalFile(outputDir, "Distribution", distModel)

    val finalDistUri = if (isFdpMode) {
      val loc = postToFdp(fdpUrl, fdpEmail, fdpPassword, "distribution", distModel)
      logger.info("Distribution created at: {}", loc)
      publish(loc, fdpEmail, fdpPassword, fdpUrl, keepDrafts)
      loc
    } else {
      initialDistUri
    }

    // 4. CSVW
    val csvwModel = if (isFhirConfigured) {
      val model = createCsvwModel(jobStats, initialCsvwUri, finalDatasetUri, vocabBase, meta.distribution.accessURL)
      if (jobStats.vocabularies.nonEmpty) {
        model.add(createConceptSchemes(jobStats, vocabBase))
      }
      model
    } else {
      val fields = meta.dataDictionary.getOrElse(List.empty)
      if (fields.isEmpty) {
        logger.warn("No FHIR server configured and no Data Dictionary sheet present — CSVW will be empty.")
      }
      createDictionaryModel(
        fields = fields,
        vocabularies = meta.dataDictionaryValueSets,
        subjectUri = initialCsvwUri,
        parentDatasetUri = finalDatasetUri,
        vocabBase = vocabBase,
        registry = registry
      )
    }

    saveLocalFile(outputDir, "CSVW", csvwModel)

    if (isFdpMode) {
      val csvwUri = postToFdp(fdpUrl, fdpEmail, fdpPassword, "csvw", csvwModel)
      logger.info("CSVW created at: {}", csvwUri)
      publish(csvwUri, fdpEmail, fdpPassword, fdpUrl, keepDrafts)

      saveLocalFile(outputDir, "Dataset", createDatasetModel(meta, jobStats, finalCatalogUri, finalDatasetUri,
        runMode, registry, variablesUri = Some(csvwUri).filter(_ => hasVariableDescription),
        structuredData = structuredData, distributionUri = Some(finalDistUri)))
      logger.info("Metadata Generation and FDP Validations are Successfully Completed")
    } else {
      logger.info("Metadata Generation is Successfully Completed")
    }

    finalCatalogUri
  }

  /**
   * Moves a created resource out of DRAFT. Failures are logged, not thrown: the resource exists either
   * way, and a demonstrator run should not abort because a state change was refused.
   */
  private def publish(uri: String, fdpEmail: String, fdpPassword: String, fdpUrl: String, keepDrafts: Boolean): Boolean = {
    if (keepDrafts) return false
    try {
      FdpClient.publishResource(uri, fdpEmail, fdpPassword, fdpUrl)
      true
    } catch {
      case e: Throwable =>
        logger.warn("Could not publish {} - it stays in DRAFT. Cause: {}", uri, e.getMessage)
        false
    }
  }

  /**
   * Posts an RDF Model to the configured FAIR Data Point.
   *
   * @param fdpUrl      FDP base URL.
   * @param fdpEmail    FDP auth email.
   * @param fdpPassword FDP auth password.
   * @param prefix      The resource prefix (e.g., "catalog", "dataset").
   * @param model       The Jena Model to post.
   * @return The Location URI returned by the FDP server.
   */
  private def postToFdp(fdpUrl: String, fdpEmail: String, fdpPassword: String, prefix: String, model: Model): String = {
    logger.info("Posting to {}...", prefix)
    val result = FdpClient.postResource(fdpUrl, prefix, model, fdpEmail, fdpPassword)
    result.location.getOrElse(throw new RuntimeException(s"FDP did not return location header for $prefix")).toString
  }

  /**
   * Writes the given Jena Model to a Turtle (.ttl) file in the output directory.
   *
   * @param outputDir The destination folder string.
   * @param name      Name of the file (e.g., "Dataset").
   * @param model     The Jena Model to write.
   */
  private def saveLocalFile(outputDir: String, name: String, model: Model): Unit = {
    val path = s"$outputDir/$name.ttl"
    logger.info("Writing local file: {}", path)
    RdfUtils.writeTurtle(path, model)
  }

  // --- MODEL FACTORIES ---

  /**
   * Creates the RDF Model for the Data Catalog.
   *
   * @param meta       Configuration object.
   * @param stats      Dynamic statistics (for temporal overrides).
   * @param subjectUri The subject URI for the Catalog (or empty string for relative).
   * @param isFdpMode  Boolean indicating if FDP mode is active to add isPartOf links.
   * @param fdpUrl     The FDP server base URL.
   * @param runMode    The current application run mode.
   * @param linkToFdpRoot Add `dct:isPartOf <fdpUrl>` (FDP mode only).
   * @return A populated Jena Model.
   */
  private def createCatalogModel(meta: MetadataUserInput, stats: DatasetStats, subjectUri: String, isFdpMode: Boolean, fdpUrl: String, runMode: String, registry: OrganizationRegistry, linkToFdpRoot: Boolean = true): Model = {
    val m = createModel()
    val catalog = createSubject(m, subjectUri).addProperty(RDF.`type`, DCAT.Catalog)

    if (meta.catalog.existing.contains(true)) return m

    val isExcel = runMode.toLowerCase == "excel"

    meta.catalog.title.foreach(catalog.addProperty(DCTerms.title, _))
    meta.catalog.description.foreach(catalog.addProperty(DCTerms.description, _))
    meta.catalog.applicableLegislation.foreach(al => addLegalResources(m, catalog, al))

    val catStart = if (!isExcel && stats.startDate.isDefined) stats.startDate else meta.catalog.temporalCoverage.flatMap(_.start)
    val catEnd = if (!isExcel && stats.endDate.isDefined) stats.endDate else meta.catalog.temporalCoverage.flatMap(_.end)

    if (catStart.isDefined || catEnd.isDefined) {
      val temporal = m.createResource().addProperty(RDF.`type`, DCTerms.PeriodOfTime)
      catStart.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(s => temporal.addProperty(DCAT.startDate, m.createTypedLiteral(s, XSDDatatype.XSDdate)))
      catEnd.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(e => temporal.addProperty(DCAT.endDate, m.createTypedLiteral(e, XSDDatatype.XSDdate)))
      catalog.addProperty(DCTerms.temporal, temporal)
    }

    meta.catalog.geographicalCoverage.foreach(_.foreach(sp => catalog.addProperty(DCTerms.spatial, safeRes(m, sp).addProperty(RDF.`type`, DCTerms.Location))))
    meta.catalog.themes.foreach(t => catalog.addProperty(DCAT.theme, safeRes(m, t)))

    meta.catalog.releaseDate.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(d => catalog.addProperty(DCTerms.issued, m.createTypedLiteral(d, XSDDatatype.XSDdate)))
    meta.catalog.modificationDate.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(d => catalog.addProperty(DCTerms.modified, m.createTypedLiteral(d, XSDDatatype.XSDdate)))
    meta.catalog.licence.foreach(l => catalog.addProperty(DCTerms.license, licenseDocument(m, l)))
    meta.catalog.homepage.foreach(h => catalog.addProperty(FOAF.homepage, safeRes(m, h).addProperty(RDF.`type`, FOAF.Document)))
    meta.catalog.rights.foreach(r => catalog.addProperty(DCTerms.rights, m.createResource().addProperty(RDF.`type`, DCTerms.RightsStatement).addProperty(DCTerms.description, r)))
    meta.catalog.language.foreach(langs => langs.foreach(l => catalog.addProperty(DCTerms.language, safeRes(m, l).addProperty(RDF.`type`, DCTerms.LinguisticSystem))))

    val agents = new AgentEmitter(m, registry)

    // :AgentShape requires foaf:name and the Catalog shape adds sh:class foaf:Agent on both paths.
    agents.resolve(meta.catalog.creatorRef, "Catalog.creator")
      .foreach(creator => catalog.addProperty(DCTerms.creator, agents.emit(creator)))

    agents.resolve(meta.catalog.publisherRef, "Catalog.publisher")
      .foreach(publisher => catalog.addProperty(DCTerms.publisher, agents.emit(publisher, requireContact = true)))

    if (linkToFdpRoot && isFdpMode && fdpUrl.nonEmpty) catalog.addProperty(DCTerms.isPartOf, safeRes(m, fdpUrl))
    m
  }

  /**
   * Emits a dct:LicenseDocument
   */
  private def licenseDocument(m: Model, licenceUri: String): Resource = {
    val node = safeRes(m, licenceUri).addProperty(RDF.`type`, DCTerms.LicenseDocument)
    val lower = licenceUri.toLowerCase
    val (licenceType, licenceLabel) =
      if (lower.contains("publicdomain") || lower.contains("/zero/")) ("PublicDomain", "Public domain")
      else if (lower.contains("by-nc")) ("NonCommercialUse", "Non commercial use only")
      else if (lower.contains("by-nd")) ("NoDerivativeWork", "No derivative work")
      else if (lower.contains("by-sa")) ("ShareAlike", "Share alike")
      else if (lower.contains("/by/") || lower.contains("by-4")) ("Attribution", "Attribution")
      else ("UnknownIPR", "Unknown IPR")
    if (!node.hasProperty(DCTerms.`type`)) {
      // skos:prefLabel is not decoration: any skos:Concept without one is rejected by the FDP's
      // Resource shape, which would fail the whole publish.
      node.addProperty(DCTerms.`type`, m.createResource(ADMS_LICENCE_TYPE_NS + licenceType)
        .addProperty(RDF.`type`, SKOS.Concept)
        .addProperty(SKOS.prefLabel, m.createLiteral(licenceLabel, "en"))
        .addProperty(SKOS.inScheme, m.createResource(ADMS_LICENCE_TYPE_SCHEME)))
    }
    node
  }

  /**
   * Helper method to map Distribution metadata parameters to an existing RDF resource.
   * Ensures SHACL compliance for formatting and node constraints.
   *
   * @param m        The Jena Model context.
   * @param dist     The Target Resource (Main, Sample, or Analytics distribution).
   * @param distMeta The extracted user input defining the distribution.
   */
  private def populateDistribution(m: Model, dist: Resource, distMeta: DistributionMetadataUserInput): Unit = {
    distMeta.accessURL.foreach(url => dist.addProperty(DCAT.accessURL, safeRes(m, url)))
    distMeta.applicableLegislation.foreach(al => addLegalResources(m, dist, al))
    distMeta.format.foreach(fmt => dist.addProperty(DCTerms.format, safeRes(m, fmt).addProperty(RDF.`type`, m.createResource(MEDIA_TYPE_EXTENT))))

    distMeta.title.foreach(dist.addProperty(DCTerms.title, _))
    distMeta.description.foreach(dist.addProperty(DCTerms.description, _))
    distMeta.license.foreach(lic => dist.addProperty(DCTerms.license, licenseDocument(m, lic)))
    distMeta.availability.foreach(av => dist.addProperty(DCATAP.availability, safeRes(m, av)))
    distMeta.byteSize.foreach(bs => dist.addProperty(DCAT.byteSize, m.createTypedLiteral(bs.toLong, XSDDatatype.XSDnonNegativeInteger)))

    distMeta.checksum.foreach { cs =>
      val checksumRes = m.createResource().addProperty(RDF.`type`, m.createResource("http://spdx.org/rdf/terms#Checksum"))
      checksumRes.addProperty(m.createProperty("http://spdx.org/rdf/terms#algorithm"), safeRes(m, cs.algorithm).addProperty(RDF.`type`, m.createResource("http://spdx.org/rdf/terms#ChecksumAlgorithm")))
      val hex = cs.value.replaceAll("[^0-9a-fA-F]", "")
      val validHex = if (hex.length % 2 != 0) hex.dropRight(1) else hex
      if (validHex.nonEmpty) {
        checksumRes.addProperty(m.createProperty("http://spdx.org/rdf/terms#checksumValue"), m.createTypedLiteral(validHex, XSDDatatype.XSDhexBinary))
      }
      dist.addProperty(m.createProperty("http://spdx.org/rdf/terms#checksum"), checksumRes)
    }

    distMeta.mediaType.foreach(mt => dist.addProperty(DCAT.mediaType,
      safeRes(m, ianaMediaType(mt, "Distribution.mediaType")).addProperty(RDF.`type`, m.createResource(MEDIA_TYPE))))
    distMeta.packagingFormat.foreach(pf => dist.addProperty(DCAT.packageFormat,
      safeRes(m, ianaMediaType(pf, "Distribution.packageFormat")).addProperty(RDF.`type`, m.createResource(MEDIA_TYPE))))
    distMeta.releaseDate.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(rd => dist.addProperty(DCTerms.issued, m.createTypedLiteral(rd, XSDDatatype.XSDdate)))
    distMeta.rights.foreach(r => dist.addProperty(DCTerms.rights, m.createResource().addProperty(RDF.`type`, DCTerms.RightsStatement).addProperty(DCTerms.description, r)))
    distMeta.spatialResolution.foreach(sr => dist.addProperty(DCAT.spatialResolutionInMeters, m.createTypedLiteral(sr, XSDDatatype.XSDdecimal)))
    distMeta.status.foreach(s => dist.addProperty(ADMS.status, safeRes(m, s)))

    distMeta.temporalResolution.filter(_.matches("^P.*")).foreach(tr => dist.addProperty(DCAT.temporalResolution, m.createTypedLiteral(tr, XSDDatatype.XSDduration)))
    distMeta.accessService.foreach(as => dist.addProperty(DCAT.accessService, safeRes(m, as)))
    distMeta.language.foreach(l => dist.addProperty(DCTerms.language, safeRes(m, l).addProperty(RDF.`type`, DCTerms.LinguisticSystem)))
    distMeta.documentation.foreach(d => dist.addProperty(FOAF.page, safeRes(m, d).addProperty(RDF.`type`, FOAF.Document)))
    distMeta.compressionFormat.foreach(cf => dist.addProperty(m.createProperty(DCAT.NS + "compressFormat"),
      safeRes(m, ianaMediaType(cf, "Distribution.compressFormat")).addProperty(RDF.`type`, m.createResource(MEDIA_TYPE))))
    distMeta.downloadURL.foreach(url => dist.addProperty(m.createProperty(DCAT.NS + "downloadURL"), safeRes(m, url)))
    distMeta.linkedSchemas.foreach(_.split("[;,\\n]").map(_.trim).filter(_.nonEmpty).foreach(ls =>
      dist.addProperty(DCTerms.conformsTo, safeRes(m, ls).addProperty(RDF.`type`, DCTerms.Standard))))
    distMeta.modificationDate.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(md => dist.addProperty(DCTerms.modified, m.createTypedLiteral(md, XSDDatatype.XSDdate)))
    distMeta.obligation.map(_.trim).filter(_.nonEmpty).foreach { ob =>
      val duty = m.createResource()
        .addProperty(RDF.`type`, m.createResource(ODRL_NS + "Duty"))
        .addProperty(RDFS.label, m.createLiteral(ob, "en"))
      val policy = m.createResource()
        .addProperty(RDF.`type`, m.createResource(ODRL_NS + "Policy"))
        .addProperty(m.createProperty(ODRL_NS + "obligation"), duty)
      dist.addProperty(m.createProperty(ODRL_NS + "hasPolicy"), policy)
    }
  }

  /**
   * Creates the RDF Model for the Primary Distribution.
   * This represents the actual downloadable file containing the cohort data.
   *
   * @param distMeta   Configuration input for the distribution.
   * @param datasetUri The URI of the parent Dataset.
   * @param subjectUri The subject URI for the Distribution.
   * @return A populated Jena Model.
   */
  private def createDistributionModel(distMeta: DistributionMetadataUserInput, datasetUri: String, subjectUri: String): Model = {
    val m = createModel()
    val dist = createSubject(m, subjectUri).addProperty(RDF.`type`, DCAT.Distribution).addProperty(DCTerms.isPartOf, m.createResource(datasetUri))
    populateDistribution(m, dist, distMeta)
    m
  }

  /**
   * Creates the RDF Model for the Dataset.
   *
   * This method incorporates both static configuration (Title, License) and dynamic
   * statistics (Record Count, Age Range) derived from the data.
   *
   * @param meta       Configuration object.
   * @param stats      Dynamic statistics (counts, age min/max).
   * @param catalogUri The URI of the parent Catalog (required for dct:isPartOf).
   * @param subjectUri The subject URI for the Dataset.
   * @param runMode    The active run mode defining dynamic fallback behavior.
   * @return A populated Jena Model.
   */
  private def createDatasetModel(meta: MetadataUserInput, stats: DatasetStats, catalogUri: String, subjectUri: String, runMode: String, registry: OrganizationRegistry, variablesUri: Option[String] = None, structuredData: Boolean = false, distributionUri: Option[String] = None): Model = {
    val m = createModel()
    val dataset = createSubject(m, subjectUri)
      .addProperty(RDF.`type`, DCAT.Dataset)
      .addProperty(DCTerms.isPartOf, m.createResource(catalogUri))

    val isExcel = runMode.toLowerCase == "excel"

    meta.dataset.datasetType.foreach(dt => dataset.addProperty(DCTerms.`type`, safeRes(m, dt)))
    meta.dataset.theme.foreach(t => dataset.addProperty(DCAT.theme, safeRes(m, t)))
    meta.dataset.title.foreach(dataset.addProperty(DCTerms.title, _))
    meta.dataset.description.foreach(dataset.addProperty(DCTerms.description, _))
    // dct:provenance takes a dct:ProvenanceStatement
    meta.dataset.provenance.map(_.trim).filter(_.nonEmpty).foreach { statement =>
      dataset.addProperty(DCTerms.provenance, m.createResource()
        .addProperty(RDF.`type`, DCTerms.ProvenanceStatement)
        .addProperty(RDFS.label, m.createLiteral(statement, "en")))
    }
    meta.dataset.version.foreach(dataset.addProperty(m.createProperty("http://www.w3.org/ns/dcat#version"), _))
    meta.dataset.applicableLegislation.foreach(al => addLegalResources(m, dataset, al))
    meta.dataset.accessRights.foreach(ar => dataset.addProperty(DCTerms.accessRights, safeRes(m, ar).addProperty(RDF.`type`, DCTerms.RightsStatement)))
    meta.dataset.frequency.foreach(f => dataset.addProperty(DCTerms.accrualPeriodicity, safeRes(m, f).addProperty(RDF.`type`, DCTerms.Frequency)))

    meta.dataset.identifier.foreach(id => dataset.addProperty(DCTerms.identifier, id.replaceAll("\\s+", "")))

    meta.dataset.keyword.foreach(_.foreach(kw => dataset.addProperty(DCAT.keyword, kw)))
    meta.dataset.spatial.foreach(_.foreach(sp => dataset.addProperty(DCTerms.spatial, safeRes(m, sp).addProperty(RDF.`type`, DCTerms.Location))))

    val dsStart = if (!isExcel && stats.startDate.isDefined) stats.startDate else meta.dataset.temporalCoverage.flatMap(_.start)
    val dsEnd = if (!isExcel && stats.endDate.isDefined) stats.endDate else meta.dataset.temporalCoverage.flatMap(_.end)

    if (dsStart.isDefined || dsEnd.isDefined) {
      val temporal = m.createResource().addProperty(RDF.`type`, DCTerms.PeriodOfTime)
      dsStart.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(s => temporal.addProperty(DCAT.startDate, m.createTypedLiteral(s, XSDDatatype.XSDdate)))
      dsEnd.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(e => temporal.addProperty(DCAT.endDate, m.createTypedLiteral(e, XSDDatatype.XSDdate)))
      dataset.addProperty(DCTerms.temporal, temporal)
    }

    val contact = m.createResource().addProperty(RDF.`type`, VCARD4.Kind)
    meta.dataset.contactPoint.email.foreach(e => contact.addProperty(VCARD4.hasEmail, safeRes(m, s"mailto:$e")))
    meta.dataset.contactPoint.page.foreach(p => contact.addProperty(VCARD4.hasURL, safeRes(m, p)))
    dataset.addProperty(DCAT.contactPoint, contact)

    meta.dataset.healthCategory.foreach { hc =>
      val hcConcept = safeRes(m, hc).addProperty(RDF.`type`, SKOS.Concept)
      hcConcept.addProperty(SKOS.prefLabel, m.createLiteral(hc.split("/").last.replace("_", " "), "en"))
      dataset.addProperty(HealthDCATAP.healthCategory, hcConcept)
    }

    meta.dataset.healthTheme.foreach { ht =>
      val htConcept = safeRes(m, ht).addProperty(RDF.`type`, SKOS.Concept)
      htConcept.addProperty(SKOS.prefLabel, m.createLiteral(ht.split("/").last.replace("_", " "), "en"))
      dataset.addProperty(HealthDCATAP.healthTheme, htConcept)
    }

    meta.dataset.populationCoverage.foreach(dataset.addLiteral(HealthDCATAP.populationCoverage, _))

    dataset.addLiteral(HealthDCATAP.hasStructuredData, m.createTypedLiteral(structuredData, XSDDatatype.XSDboolean))
    variablesUri.filter(_.trim.nonEmpty).foreach(uri => dataset.addProperty(HealthDCATAP.hasVariables, m.createResource(uri)))

    distributionUri.filter(_.trim.nonEmpty).foreach(uri => dataset.addProperty(DCAT.distribution, m.createResource(uri)))

    val numRec = if (!isExcel && stats.recordCount > 0) stats.recordCount else meta.dataset.numRecords.map(_.toLong).getOrElse(0L)
    val numPat = if (!isExcel && stats.uniquePatients > 0) stats.uniquePatients else meta.dataset.numUniqueIndividual.map(_.toLong).getOrElse(0L)
    val minA = if (!isExcel && stats.minAge > 0) stats.minAge else meta.dataset.minAge.getOrElse(0)
    val maxA = if (!isExcel && stats.maxAge > 0) stats.maxAge else meta.dataset.maxAge.getOrElse(0)

    dataset.addLiteral(HealthDCATAP.numberOfRecords, m.createTypedLiteral(numRec, XSDDatatype.XSDnonNegativeInteger))
    dataset.addLiteral(HealthDCATAP.numberOfUniqueIndividuals, m.createTypedLiteral(numPat, XSDDatatype.XSDnonNegativeInteger))
    dataset.addLiteral(HealthDCATAP.minTypicalAge, m.createTypedLiteral(minA, XSDDatatype.XSDnonNegativeInteger))
    dataset.addLiteral(HealthDCATAP.maxTypicalAge, m.createTypedLiteral(maxA, XSDDatatype.XSDnonNegativeInteger))

    val agents = new AgentEmitter(m, registry)

    // :PublisherShape and :HDABShape both require foaf:name and exactly one dcat:contactPoint.
    agents.resolve(meta.dataset.publisherRef, "Dataset.publisher")
      .foreach(publisher => dataset.addProperty(DCTerms.publisher, agents.emit(publisher, requireContact = true)))

    agents.resolve(meta.dataset.hdabRef, "Dataset.hdab")
      .foreach(hdabAgent => dataset.addProperty(HealthDCATAP.hdab, agents.emit(hdabAgent, requireContact = true)))

    // geodcatap:custodian - the party responsible for holding the data, distinct from the publisher.
    agents.resolve(meta.dataset.custodianRef, "Dataset.custodian")
      .foreach { custodian =>
        // Mandatory on a custodian in R9; true only when the input says so explicitly
        val node = agents.emit(custodian, requireContact = true)
          .addLiteral(HealthDCATAP.trustedHealthDataHolder, custodian.trustedHealthDataHolder.getOrElse(false))
        dataset.addProperty(GEODCATAP.custodian, node)
      }

    // dqv:hasQualityAnnotation expects a dqv:QualityCertificate pointing back at the dataset
    Option(meta.dataset.qualityAnnotation).map(_.trim).filter(_.nonEmpty).foreach { qa =>
      val certificate = m.createResource()
        .addProperty(RDF.`type`, DQV.QualityCertificate)
        .addProperty(OA.hasTarget, dataset)
        .addProperty(OA.motivatedBy, DQV.qualityAssessment)
      if (isAbsoluteIri(qa)) certificate.addProperty(OA.hasBody, safeRes(m, qa))
      else certificate.addProperty(RDFS.label, m.createLiteral(qa, "en"))
      dataset.addProperty(DQV.hasQualityAnnotation, certificate)
    }

    // --- OPTIONALS ---
    meta.dataset.conformsTo.map(_.trim).filter(_.nonEmpty).foreach { c =>
      HealthDataEuNal.standard(c) match {
        case Some(value) =>
          dataset.addProperty(DCTerms.conformsTo,
            nalConcept(m, value, HealthDataEuNal.STANDARD_SCHEME, DCTerms.Standard))
        case None =>
          logger.warn("dct:conformsTo value '{}' has no HealthData@EU standard concept. It is emitted " +
            "unchanged, and it will fail the R9 :ConformsToRestriction at sh:Violation severity.", c)
          dataset.addProperty(DCTerms.conformsTo, safeRes(m, c).addProperty(RDF.`type`, DCTerms.Standard))
      }
    }
    meta.dataset.documentation.foreach(d => dataset.addProperty(FOAF.page, safeRes(m, d).addProperty(RDF.`type`, FOAF.Document)))
    meta.dataset.alternative.foreach(_.foreach(a => dataset.addProperty(DCTerms.alternative, a)))

    // Anything without a scheme is dropped rather than being emitted as a relative IRI.
    val candidateCodingSystems =
      if (!isExcel && stats.codingSystems.nonEmpty) stats.codingSystems
      else meta.dataset.codingSystems.getOrElse(Seq.empty)
    val (usableCodingSystems, rejectedCodingSystems) =
      candidateCodingSystems.map(_.trim).filter(_.nonEmpty).distinct.partition(isAbsoluteIri)
    if (rejectedCodingSystems.nonEmpty) {
      logger.warn("Ignoring {} coding system value(s) that are not absolute IRIs: {}",
        rejectedCodingSystems.size, rejectedCodingSystems.mkString(", "))
    }
    val (mappedCodingSystems, unmappedCodingSystems) =
      usableCodingSystems.map(cs => cs -> HealthDataEuNal.codingSystem(cs)).partition(_._2.isDefined)
    if (unmappedCodingSystems.nonEmpty) {
      logger.warn("{} coding system(s) have no HealthData@EU concept. They are emitted unchanged, and " +
        "each one will fail the R9 :HasCodingSystemRestriction at sh:Violation severity: {}",
        unmappedCodingSystems.size, unmappedCodingSystems.map(_._1).mkString(", "))
    }
    val conformingCodingSystems = mappedCodingSystems.flatMap(_._2).distinct
    conformingCodingSystems.foreach(cs => dataset.addProperty(HealthDCATAP.hasCodingSystem,
      nalConcept(m, cs, HealthDataEuNal.CODING_SYSTEM_SCHEME, DCTerms.Standard)))
    unmappedCodingSystems.map(_._1).distinct
      .filterNot(conformingCodingSystems.contains)
      .foreach(cs => dataset.addProperty(HealthDCATAP.hasCodingSystem,
        safeRes(m, cs).addProperty(RDF.`type`, DCTerms.Standard)))
    meta.dataset.codeValues.foreach { codes =>
      codes.map(_.notation.trim).filter(_.nonEmpty).distinct.foreach { notation =>
        dataset.addProperty(HealthDCATAP.hasCodeValues, m.createLiteral(notation))
      }
    }

    meta.dataset.retentionPeriod.foreach { period =>
      val temp = m.createResource().addProperty(RDF.`type`, DCTerms.PeriodOfTime)
      period.start.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(s => temp.addProperty(DCAT.startDate, m.createTypedLiteral(s, XSDDatatype.XSDdate)))
      period.end.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(e => temp.addProperty(DCAT.endDate, m.createTypedLiteral(e, XSDDatatype.XSDdate)))
      dataset.addProperty(HealthDCATAP.retentionPeriod, temp)
    }

    // DPV-PD terms are referenced by IRI, so the shape's dpv:PersonalData class check only passes
    // if the graph says what they are.
    meta.dataset.personalData.foreach(_.foreach { pd =>
      dataset.addProperty(DPV.hasPersonalData, safeRes(m, pd.trim).addProperty(RDF.`type`, DPV.PersonalData))
    })
    meta.dataset.landingPage.foreach(lp => dataset.addProperty(DCAT.landingPage, safeRes(m, lp).addProperty(RDF.`type`, FOAF.Document)))
    meta.dataset.language.foreach(l => dataset.addProperty(DCTerms.language, safeRes(m, l).addProperty(RDF.`type`, DCTerms.LinguisticSystem)))
    meta.dataset.modificationDate.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(md => dataset.addProperty(DCTerms.modified, m.createTypedLiteral(md, XSDDatatype.XSDdate)))
    meta.dataset.releaseDate.filter(_.matches("\\d{4}-\\d{2}-\\d{2}")).foreach(rd => dataset.addProperty(DCTerms.issued, m.createTypedLiteral(rd, XSDDatatype.XSDdate)))

    meta.dataset.otherIdentifier.foreach(_.foreach { oi =>
      val idNode = m.createResource()
        .addProperty(RDF.`type`, ADMS.Identifier)
        .addProperty(SKOS.notation, m.createTypedLiteral(oi, XSDDatatype.XSDstring))
      dataset.addProperty(ADMS.identifier, idNode)
    })

    meta.dataset.qualifiedAttribution.foreach(_.foreach { qa =>
      val attr = m.createResource().addProperty(RDF.`type`, PROV.Attribution)
      // The attribution's name cell holds an Organization ID.
      attr.addProperty(PROV.agent, agents.emit(
        agents.resolve(Some(qa.name), "Dataset.qualifiedAttribution").get))
      // dcat:hadRole takes an IRI from a controlled vocabulary. A word such as "sponsor" would be resolved to file:///.../sponsor.
      qa.role.map(_.trim).filter(_.nonEmpty).foreach { r =>
        if (isAbsoluteIri(r)) attr.addProperty(DCAT.hadRole, safeRes(m, r))
        else logger.warn("Dataset.qualifiedAttribution role '{}' is not an absolute IRI; dcat:hadRole omitted.", r)
      }
      dataset.addProperty(PROV.qualifiedAttribution, attr)
    })

    meta.dataset.spatialResolution.foreach(sr => dataset.addProperty(DCAT.spatialResolutionInMeters, m.createTypedLiteral(sr, XSDDatatype.XSDdecimal)))
    meta.dataset.temporalResolution.filter(_.matches("^P.*")).foreach(tr => dataset.addProperty(DCAT.temporalResolution, m.createTypedLiteral(tr, XSDDatatype.XSDduration)))
    meta.dataset.versionNotes.foreach(vn => dataset.addProperty(ADMS.versionNotes, vn))
    meta.dataset.wasGeneratedBy.foreach(_.foreach(wg => dataset.addProperty(PROV.wasGeneratedBy, safeRes(m, wg).addProperty(RDF.`type`, PROV.Activity))))
    // dpv:hasPurpose and dpv:hasLegalBasis take typed nodes carrying the text as dct:description
    meta.dataset.purpose.map(_.trim).filter(_.nonEmpty).foreach { p =>
      dataset.addProperty(DPV.hasPurpose, m.createResource()
        .addProperty(RDF.`type`, DPV.Purpose)
        .addProperty(DCTerms.description, m.createLiteral(p, "en")))
    }

    meta.dataset.legalBasis.map(_.trim).filter(_.nonEmpty).foreach { lb =>
      val node = m.createResource()
        .addProperty(RDF.`type`, DPV.LegalBasis)
        .addProperty(DCTerms.description, m.createLiteral(lb, "en"))
      meta.dataset.applicableLegislation.toSeq
        .flatMap(legalResourceValues)
        .foreach(al => node.addProperty(DCTerms.source, safeRes(m, al)))
      dataset.addProperty(DPV.hasLegalBasis, node)
    }

    agents.resolve(meta.dataset.creatorRef, "Dataset.creator")
      .foreach(creator => dataset.addProperty(DCTerms.creator, agents.emit(creator)))

    meta.dataset.sample.foreach { s =>
      val sample = m.createResource().addProperty(RDF.`type`, DCAT.Distribution)
      populateDistribution(m, sample, s)
      dataset.addProperty(ADMS.sample, sample)
    }

    meta.dataset.analytics.foreach { a =>
      val analyticsDist = m.createResource().addProperty(RDF.`type`, DCAT.Distribution)
      populateDistribution(m, analyticsDist, a)
      // Dedicated property for the analytics distribution
      dataset.addProperty(HealthDCATAP.analytics, analyticsDist)
    }

    m
  }

  /**
   * Generates a CSV on the Web (CSVW) schema model.
   * This describes the structure of the CSV file, including column names and data types.
   *
   * @param stats      DatasetStats containing the column definitions extracted from the dataframe.
   * @param subjectUri The URI assigned to the CSVW Resource by the FDP server.
   * @param parentUri  The URI of the parent Dataset (dct:isPartOf)
   * @param vocabBase  Base URI for csvw:propertyUrl values.
   * @return A populated Jena Model representing the CSVW schema.
   */
  private def createCsvwModel(stats: DatasetStats, subjectUri: String, parentUri: String, vocabBase: String, csvUrl: Option[String] = None): Model = {
    val m = createModel()

    val title = stats.csvwTitle.getOrElse("Cohort Data Schema")
    val tableGroup = createSubject(m, subjectUri)
      .addProperty(RDF.`type`, CSVW.TableGroup)
      .addProperty(DCTerms.title, m.createLiteral(title, "en"))
      .addProperty(DCTerms.description, m.createLiteral("CSVW schema describing the flattened cohort dataset.", "en"))

    if (parentUri.nonEmpty) {
      tableGroup.addProperty(DCTerms.isPartOf, m.createResource(parentUri))
    }

    val table = m.createResource("urn:uuid:" + UUID.randomUUID())
      .addProperty(RDF.`type`, CSVW.Table)
      .addProperty(DCTerms.title, m.createLiteral(title, "en"))
    val qudtUnit = m.createProperty("http://qudt.org/schema/qudt/unit")

    // csvw:url is 0..1. It points at the CSV the schema describes, so it takes the distribution's access URL. Omitted when none is configured, rather than emitting a placeholder.
    stats.csvwUrl.orElse(csvUrl).map(_.trim).filter(u => u.nonEmpty && isAbsoluteIri(u))
      .foreach(u => table.addProperty(m.createProperty(CSVW.NS + "url"), m.createResource(u)))

    tableGroup.addProperty(CSVW.table, table)

    stats.columns.foreach { case (colName, colType) =>
      val col = m.createResource("urn:uuid:" + UUID.randomUUID())
        .addProperty(RDF.`type`, CSVW.Column)

      val sanitizedName = colName.toLowerCase.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "")
      val info = stats.columnInfo.get(colName)

      col.addProperty(CSVW.name, m.createTypedLiteral(sanitizedName, XSDDatatype.XSDstring))
      col.addProperty(CSVW.title, m.createLiteral(info.map(_.title).filter(_.trim.nonEmpty).getOrElse(colName), "en"))
      col.addProperty(DCTerms.description,
        m.createLiteral(stats.columnDescriptions.getOrElse(colName, s"Data values for $colName"), "en"))

      val vocabularyUrl = stats.columnToVocabId.get(colName).filter(stats.vocabularies.contains).map(id => s"$vocabBase/$id")
      vocabularyUrl.orElse(info.flatMap(_.propertyUrl).filter(u => u.trim.nonEmpty && isAbsoluteIri(u)))
        .foreach(u => col.addProperty(CSVW.propertyUrl, m.createResource(u)))

      val dt = info.map(_.datatype).filter(_.trim.nonEmpty).getOrElse(colType.toLowerCase match {
        case t if t.contains("int") || t.contains("long") => "integer"
        case t if t.contains("double") || t.contains("float") => "double"
        case t if t.contains("binary") => "binary"
        case _ => "string"
      })
      col.addProperty(CSVW.datatype, m.createTypedLiteral(dt, XSDDatatype.XSDstring))
      info.flatMap(_.unit).filter(_.trim.nonEmpty).foreach(u => col.addProperty(qudtUnit, u))

      table.addProperty(CSVW.column, col)
    }

    // The codes of the dataset's code column (abacus_* jobs) are described in the SKOS vocabularies, not as tables.
    m
  }

  /**
   * Generates SKOS vocabularies for categorical columns in the dataset.
   * This maps raw codes (from FHIR Questionnaires) to human-readable display labels.
   *
   * @param stats DatasetStats containing the extracted vocabularies map.
   * @param vocabBase Base URI for the emitted SKOS scheme URIs.
   * @return A populated Jena Model containing SKOS Concept Schemes.
   */
  private def createConceptSchemes(stats: DatasetStats, vocabBase: String): Model = {
    val m = createModel()
    stats.vocabularies.foreach { case (colName, options) =>
      val schemeUri = s"$vocabBase/$colName"
      val scheme = m.createResource(schemeUri).addProperty(RDF.`type`, SKOS.ConceptScheme).addProperty(DCTerms.title, s"Vocabulary for $colName")
      options.foreach { case (code, display) =>
        val concept = m.createResource(s"$schemeUri/$code")
          .addProperty(RDF.`type`, SKOS.Concept)
          .addProperty(SKOS.inScheme, scheme)
          .addProperty(SKOS.notation, code)
          .addProperty(SKOS.prefLabel, m.createLiteral(display, "en"))
        scheme.addProperty(SKOS.hasTopConcept, concept)
      }
    }

    // Code details (abacus_* jobs): each code of the dataset's code column gets its description, datatype, unit,
    // standard concept and value set; each questionnaire / observation type becomes a collection of its codes.
    val qudtUnit = m.createProperty("http://qudt.org/schema/qudt/unit")
    val codeSchemes = stats.columnToVocabId.values.toSeq.distinct.filter(stats.vocabularies.contains)
    stats.dictionaries.filter(_.entries.nonEmpty).foreach { dictionary =>
      val members = dictionary.entries.flatMap { entry =>
        codeSchemes.find(id => stats.vocabularies(id).contains(entry.code)).map { id =>
          val concept = m.createResource(s"$vocabBase/$id/${entry.code}")
            .addProperty(SKOS.definition, m.createLiteral(entry.description, "en"))
            .addProperty(CSVW.datatype, m.createTypedLiteral(entry.datatype, XSDDatatype.XSDstring))
          entry.unit.filter(_.nonEmpty).foreach(u => concept.addProperty(qudtUnit, u))
          entry.propertyUrl.filter(_.nonEmpty).foreach(u => concept.addProperty(SKOS.exactMatch, m.createResource(u)))
          entry.valueSetId.filter(stats.vocabularies.contains)
            .foreach(vs => concept.addProperty(RDFS.seeAlso, m.createResource(s"$vocabBase/$vs")))
          id -> concept
        }
      }
      members.headOption.foreach { case (schemeId, _) =>
        val key = dictionary.title.toLowerCase.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "")
        val collection = m.createResource(s"$vocabBase/$schemeId/group/$key")
          .addProperty(RDF.`type`, SKOS.Collection)
          .addProperty(SKOS.prefLabel, m.createLiteral(dictionary.title, "en"))
          .addProperty(SKOS.definition, m.createLiteral(dictionary.description, "en"))
        members.foreach { case (_, concept) => collection.addProperty(SKOS.member, concept) }
      }
    }
    m
  }

  /**
   * Creates a standalone Dictionary RDF Model from parsed Data Dictionary fields.
   * Generates a CSVW TableGroup describing each variable with its metadata.
   * (name, title, datatype, description, propertyUrl, unit)
   *
   * Used by the "dictionary" job to produce a Dictionary.ttl without requiring any FHIR extraction or Dataset/Distribution context.
   * @param fields The list of CsvwField entries parsed from the Data Dictionary Excel sheet.
   * @param vocabularies Map of variable name to its code -> display pairs from Value Sets sheet.
   * @param vocabBase Base URI used for emitted SKOS scheme + concept URIs.
   * @return A populated Jena Model representing the dictionary as a CSVW schema with SKOS vocabularies.
   */
  def createDictionaryModel(fields: List[CsvwField], vocabularies: Map[String, Map[String, String]] = Map.empty, subjectUri: String = "", parentDatasetUri: String = "", vocabBase: String = DEFAULT_VOCAB_BASE, registry: OrganizationRegistry = OrganizationRegistry.empty(DEFAULT_VOCAB_BASE)): Model = {
    val m = createModel()
    val qudtUnit = m.createProperty("http://qudt.org/schema/qudt/unit")

    val COHORT_NS = "http://example.org/cohort#"
    m.setNsPrefix("cohort", COHORT_NS)
    val cohortSampleSize = m.createProperty(COHORT_NS + "sampleSize")
    val cohortIsIdentifier = m.createProperty(COHORT_NS + "isIdentifier")
    val cohortSelectionStatus = m.createProperty(COHORT_NS + "selectionStatus")
    val cohortConditionalOn = m.createProperty(COHORT_NS + "conditionalOn")
    val cohortFromStudy = m.createProperty(COHORT_NS + "fromStudy")

    val responsibleRole = m.createResource("http://example.org/cohort/role/responsible")

    val agents = new AgentEmitter(m, registry)

    // URI-safe slug for SKOS concept fragments (Study, Group)
    def slug(s: String): String = s.trim.replaceAll("\\s+", "_").replaceAll("[<>\"{}|\\\\^`#]", "")

    val tableGroup = createSubject(m, subjectUri)
      .addProperty(RDF.`type`, CSVW.TableGroup)
      .addProperty(DCTerms.title, m.createLiteral("Data Dictionary Schema", "en"))
      .addProperty(DCTerms.description, m.createLiteral("CSVW schema describing the variables defined in the data dictionary.", "en"))

    if (parentDatasetUri.nonEmpty) {
      tableGroup.addProperty(DCTerms.isPartOf, m.createResource(parentDatasetUri))
    }

    val table = m.createResource(s"urn:uuid:${UUID.randomUUID()}")
      .addProperty(RDF.`type`, CSVW.Table)
      .addProperty(DCTerms.title, m.createLiteral("Variable Definitions", "en"))

    tableGroup.addProperty(CSVW.table, table)

    val studyScheme = m.createResource(s"$vocabBase/study")
      .addProperty(RDF.`type`, SKOS.ConceptScheme)
      .addProperty(DCTerms.title, m.createLiteral("Studies / Cohorts", "en"))

    val sectionScheme = m.createResource(s"$vocabBase/section")
      .addProperty(RDF.`type`, SKOS.ConceptScheme)
      .addProperty(DCTerms.title, m.createLiteral("Variable groups / sections", "en"))

    val parentGroupScheme = m.createResource(s"$vocabBase/parent-group")
      .addProperty(RDF.`type`, SKOS.ConceptScheme)
      .addProperty(DCTerms.title, m.createLiteral("Parent groups (coarser groupings above Section)", "en"))

    val selectionScheme = m.createResource(s"$vocabBase/selection")
      .addProperty(RDF.`type`, SKOS.ConceptScheme)
      .addProperty(DCTerms.title, m.createLiteral("Variable selection / inclusion status", "en"))

    fields.foreach { f =>
      val col = m.createResource(s"urn:uuid:${UUID.randomUUID()}")
        .addProperty(RDF.`type`, CSVW.Column)

      col.addProperty(CSVW.name, m.createTypedLiteral(f.name, XSDDatatype.XSDstring))
      col.addProperty(CSVW.title, m.createLiteral(f.title, "en"))
      col.addProperty(CSVW.datatype, m.createTypedLiteral(f.datatype, XSDDatatype.XSDstring))
      f.description.foreach(d => col.addProperty(DCTerms.description, m.createLiteral(d, "en")))
      f.propertyUrl.filter(_.nonEmpty).foreach(p => col.addProperty(CSVW.propertyUrl, m.createResource(p)))
      f.unit.filter(_.nonEmpty).foreach(u => col.addProperty(qudtUnit, u))

      // Repetition Period -> dcat:temporalResolution
      f.repetitionPeriod.map(_.trim.toUpperCase).filter(_.nonEmpty).foreach { period =>
        if (period.matches(ISO_DURATION_PATTERN)) {
          col.addProperty(DCAT.temporalResolution, m.createTypedLiteral(period, XSDDatatype.XSDduration))
          DURATION_TO_EU_FREQUENCY.get(period).foreach { code =>
            col.addProperty(DCTerms.accrualPeriodicity,
              m.createResource(FREQUENCY_AUTHORITY_NS + code).addProperty(RDF.`type`, DCTerms.Frequency))
          }
        } else {
          logger.warn("Invalid Repetition Period '{}' for variable '{}'; expected an ISO-8601 duration such as P6M or P1Y. Skipping.", period, f.name)
        }
      }

      f.study.filter(_.nonEmpty).foreach { s =>
        val concept = m.createResource(s"$vocabBase/study/${slug(s)}")
          .addProperty(RDF.`type`, SKOS.Concept)
          .addProperty(SKOS.inScheme, studyScheme)
          .addProperty(SKOS.prefLabel, m.createLiteral(s, "en"))
        studyScheme.addProperty(SKOS.hasTopConcept, concept)
        col.addProperty(cohortFromStudy, concept)
      }

      f.group.filter(_.nonEmpty).foreach { g =>
        val concept = m.createResource(s"$vocabBase/section/${slug(g)}")
          .addProperty(RDF.`type`, SKOS.Concept)
          .addProperty(SKOS.inScheme, sectionScheme)
          .addProperty(SKOS.prefLabel, m.createLiteral(g, "en"))
        sectionScheme.addProperty(SKOS.hasTopConcept, concept)
        col.addProperty(SKOS.broader, concept)
      }

      f.subpopulation.filter(_.nonEmpty).foreach(sp =>
        col.addLiteral(HealthDCATAP.populationCoverage, sp)
      )

      f.sampleSize.filter(_.nonEmpty).foreach { n =>
        n.trim.toLongOption match {
          case Some(v) => col.addLiteral(cohortSampleSize, m.createTypedLiteral(v, XSDDatatype.XSDnonNegativeInteger))
          case None    => col.addProperty(cohortSampleSize, m.createLiteral(n, "en"))
        }
      }

      f.dataOwner.filter(_.nonEmpty).foreach { owner =>
        col.addProperty(DCTerms.rightsHolder, agents.emit(agents.resolveDictionaryAgent(owner)))
      }

      f.identifier.filter(_.nonEmpty).foreach { flag =>
        val truthy = Set("yes", "y", "true", "1")
        val v = truthy.contains(flag.trim.toLowerCase)
        col.addLiteral(cohortIsIdentifier, m.createTypedLiteral(v, XSDDatatype.XSDboolean))
      }

      // Selection -> SKOS Concept
      f.selection.filter(_.nonEmpty).foreach { s =>
        val concept = m.createResource(s"$vocabBase/selection/${slug(s)}")
          .addProperty(RDF.`type`, SKOS.Concept)
          .addProperty(SKOS.inScheme, selectionScheme)
          .addProperty(SKOS.prefLabel, m.createLiteral(s, "en"))
        selectionScheme.addProperty(SKOS.hasTopConcept, concept)
        col.addProperty(cohortSelectionStatus, concept)
      }

      // Parent Group -> skos:broader
      f.parentGroup.filter(_.nonEmpty).foreach { pg =>
        val concept = m.createResource(s"$vocabBase/parent-group/${slug(pg)}")
          .addProperty(RDF.`type`, SKOS.Concept)
          .addProperty(SKOS.inScheme, parentGroupScheme)
          .addProperty(SKOS.prefLabel, m.createLiteral(pg, "en"))
        parentGroupScheme.addProperty(SKOS.hasTopConcept, concept)
        col.addProperty(SKOS.broader, concept)
      }

      // Responsible -> prov:qualifiedAttribution
      f.responsible.filter(_.nonEmpty).foreach { person =>
        val attribution = m.createResource()
          .addProperty(RDF.`type`, PROV.Attribution)
          .addProperty(DCAT.hadRole, responsibleRole)
          .addProperty(PROV.agent, agents.emit(agents.resolveDictionaryAgent(person)))
        col.addProperty(PROV.qualifiedAttribution, attribution)
      }

      // Note -> skos:scopeNote
      f.note.filter(_.nonEmpty).foreach(n =>
        col.addProperty(SKOS.scopeNote, m.createLiteral(n, "en"))
      )

      // Min / Max -> csvw:minimum, csvw:maximum
      def emitBoundary(prop: org.apache.jena.rdf.model.Property, raw: String): Unit = {
        val t = raw.trim
        t.toLongOption match {
          case Some(v) => col.addLiteral(prop, m.createTypedLiteral(v, XSDDatatype.XSDinteger))
          case None => t.toDoubleOption match {
            case Some(v) => col.addLiteral(prop, m.createTypedLiteral(v, XSDDatatype.XSDdouble))
            case None    => col.addProperty(prop, m.createLiteral(t, "en"))
          }
        }
      }
      f.minValue.filter(_.nonEmpty).foreach(emitBoundary(CSVW.minimum, _))
      f.maxValue.filter(_.nonEmpty).foreach(emitBoundary(CSVW.maximum, _))

      // Required -> csvw:required xsd:boolean
      f.required.filter(_.nonEmpty).foreach { flag =>
        val truthy = Set("yes", "y", "true", "1")
        val v = truthy.contains(flag.trim.toLowerCase)
        col.addLiteral(CSVW.required, m.createTypedLiteral(v, XSDDatatype.XSDboolean))
      }

      // Conditional On -> cohort:conditionalOn literal
      f.conditionalOn.filter(_.nonEmpty).foreach(expr =>
        col.addProperty(cohortConditionalOn, m.createLiteral(expr, "en"))
      )

      table.addProperty(CSVW.column, col)
    }

    // Embed SKOS ConceptSchemes for variables with value sets (same pattern as createConceptSchemes)
    vocabularies.foreach { case (varName, options) =>
      val schemeUri = s"$vocabBase/$varName"
      val scheme = m.createResource(schemeUri)
        .addProperty(RDF.`type`, SKOS.ConceptScheme)
        .addProperty(DCTerms.title, s"Vocabulary for $varName")

      options.foreach { case (code, display) =>
        val concept = m.createResource(s"$schemeUri/$code")
          .addProperty(RDF.`type`, SKOS.Concept)
          .addProperty(SKOS.inScheme, scheme)
          .addProperty(SKOS.notation, code)
          .addProperty(SKOS.prefLabel, m.createLiteral(display, "en"))
        scheme.addProperty(SKOS.hasTopConcept, concept)
      }
    }
    m
  }
}