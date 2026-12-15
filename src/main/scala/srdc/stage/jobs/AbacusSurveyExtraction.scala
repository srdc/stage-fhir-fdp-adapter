package srdc.stage.jobs

import io.onfhir.spark.SparkOnFhir
import io.onfhir.spark.SparkOnFhirConversions._
import org.apache.spark.sql.functions._
import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.slf4j.{Logger, LoggerFactory}
import srdc.stage.config.AppConfig
import srdc.stage.rdf.{CodeDictionary, DatasetStats, DictionaryEntry, MetadataUserInput}

object AbacusSurveyExtraction extends BaseExtraction {
  override protected val logger: Logger = LoggerFactory.getLogger(getClass)

  val QuestionCodesVocabId = "question_codes"

  private def itemDatatype(t: String): Option[String] = Option(t).map(_.toLowerCase).collect {
    case "integer" => "integer"
    case "decimal" | "quantity" => "double"
    case "boolean" => "boolean"
    case "date" => "date"
    case "datetime" => "dateTime"
    case "time" => "time"
    case "choice" | "open-choice" | "coding" | "string" | "text" | "url" => "string"
  }

  val SubFolder = "abacus_survey"

  private def questionnaireIdOf(reference: Column): Column =
    element_at(split(regexp_replace(reference, "\\|.*$", ""), "/"), -1)

  private def load(appConfig: AppConfig)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): (DataFrame, DataFrame, DataFrame) = (
    sparkOnFhir.load(s"QuestionnaireResponse?_searchafter${buildDateFilter(appConfig, "authored")}").cache(),
    sparkOnFhir.load("Questionnaire?_searchafter").cache(),
    loadPatients()
  )

  override def extractDataAndStats(appConfig: AppConfig, staticMetadata: MetadataUserInput)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): (DataFrame, DatasetStats, String) = {
    val (rawQR, rawQ, rawPat) = load(appConfig)
    buildDataset(rawQR, rawQ, rawPat, SubFolder)
  }

  override def extractDatasets(appConfig: AppConfig, staticMetadata: MetadataUserInput)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): Seq[(DataFrame, DatasetStats, String, MetadataUserInput)] = {
    import spark.implicits._
    val (rawQR, rawQ, rawPat) = load(appConfig)

    val ids: Seq[String] = rawQR
      .select(questionnaireIdOf(col("questionnaire")).as("q_id"))
      .where($"q_id".isNotNull && $"q_id" =!= "")
      .distinct().as[String].collect().toSeq.sorted

    def s(r: Row, f: String): Option[String] = Option(r.getAs[Any](f)).map(_.toString).filter(_.trim.nonEmpty)
    val names: Map[String, String] = rawQ
      .fcolumn("id", "q_id")
      .fcolumn("title", "q_title")
      .fcolumn("name", "q_name")
      .extract()
      .collect()
      .flatMap(r => s(r, "q_id").map(id => id -> s(r, "q_title").orElse(s(r, "q_name")).getOrElse(s"Questionnaire/$id")))
      .toMap

    val baseKeys = ids.map(id => id -> AbacusDictionaries.vocabId(names.getOrElse(id, s"questionnaire_$id")))
    val clashing = baseKeys.groupBy(_._2).collect { case (k, v) if v.size > 1 => k }.toSet
    val keys = baseKeys.map { case (id, k) => id -> (if (clashing.contains(k)) s"${k}_${AbacusDictionaries.vocabId(id)}" else k) }

    if (staticMetadata.dataset.existing.contains(true)) {
      logger.info("Existing Dataset given: each questionnaire's data dictionary (CSVW) is attached to it.")
    }
    logger.info(s"Abacus survey: ${ids.size} questionnaire(s): ${keys.map(_._2).mkString(", ")}")

    keys.map { case (id, key) =>
      val name = names.getOrElse(id, s"Questionnaire/$id")
      val qr = rawQR.where(questionnaireIdOf(col("questionnaire")) === id).cache()
      val q = rawQ.where($"id" === id)
      val (data, stats, folder) = buildDataset(qr, q, rawPat, s"$SubFolder/$key")
      (data, stats.copy(csvwTitle = Some(name),
        csvwUrl = staticMetadata.distribution.accessURL.map(u => s"${u.stripSuffix("/")}/${key.replace('_', '-')}")),
        folder, staticMetadata)
    }
  }

  private def buildDataset(rawQR: DataFrame, rawQ: DataFrame, rawPat: DataFrame, subFolder: String)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): (DataFrame, DatasetStats, String) = {
    import spark.implicits._

    val (surveys, vocabularies, _) = SurveyExtraction.extractSurveys(rawQR, rawQ, rawPat, rawValues = true)
    val data = surveys
      .withColumnRenamed("code", "question_code")
      .withColumnRenamed("display", "question_text")
      .withColumnRenamed("answer", "question_answer")
      .select("pid", "question_code", "question_text", "question_answer", "date")
      .orderBy("pid", "date", "question_code")

    val answered: Seq[Row] = rawQR
      .fcolumn("questionnaire", "questionnaire_ref")
      .frepeat(
        _
          .fcolumn("linkId", "question_id")
          .fcolumn("text", "text_resp")
          .fcolumn("answer[0].valueCoding.code", "val_code")
          .fcolumn("answer[0].valueInteger", "val_integer")
          .fcolumn("answer[0].valueDecimal", "val_decimal")
          .fcolumn("answer[0].valueBoolean", "val_boolean")
          .fcolumn("answer[0].valueDate", "val_date", "string")
          .fcolumn("answer[0].valueDateTime", "val_datetime", "string")
          .fcolumn("answer[0].valueQuantity.value", "val_qty"),
        "item",
        "answer.item"
      )
      .extract()
      .withColumn("q_id", element_at(split($"questionnaire_ref", "/"), -1))
      .withColumn("kind",
        when($"val_code".isNotNull, lit("string"))
          .when($"val_integer".isNotNull, lit("integer"))
          .when($"val_decimal".isNotNull || $"val_qty".isNotNull, lit("double"))
          .when($"val_boolean".isNotNull, lit("boolean"))
          .when($"val_date".isNotNull, lit("date"))
          .when($"val_datetime".isNotNull, lit("dateTime"))
          .otherwise(lit("string")))
      .where($"question_id".isNotNull)
      .select("q_id", "question_id", "text_resp", "kind")
      .distinct()
      .collect()
      .toSeq

    def s(r: Row, f: String): Option[String] = Option(r.getAs[Any](f)).map(_.toString).filter(_.trim.nonEmpty)

    val usedQuestionnaireIds = answered.flatMap(s(_, "q_id")).distinct

    val definitions: Seq[Row] = rawQ
      .where($"id".isInCollection(usedQuestionnaireIds))
      .fcolumn("id", "q_id")
      .fcolumn("title", "q_title")
      .fcolumn("name", "q_name")
      .fcolumn("code.first().code", "q_code")
      .fcolumn("code.first().system", "q_code_system")
      .frepeat(
        _
          .fcolumn("linkId", "question_id")
          .fcolumn("text", "text_def")
          .fcolumn("type", "item_type")
          .fcolumn("required", "required"),
        "item",
        "item"
      )
      .extract()
      .collect()
      .toSeq

    def entryFor(code: String, text: String, questionnaireTitle: String, datatype: String,
                 required: Boolean, source: String): DictionaryEntry = {
      val coded = vocabularies.contains(code)
      DictionaryEntry(
        code = code,
        title = text,
        description = s"$text ($questionnaireTitle)" +
          (if (required) "; required" else "") +
          (if (coded) s"; coded, question_answer holds the code of the chosen answer option (labels in the $code value set)" else "") +
          s". Source: $source.",
        datatype = if (coded) "string" else datatype,
        valueSetId = if (coded) Some(code) else None
      )
    }

    val defined: Seq[CodeDictionary] = definitions
      .groupBy(r => s(r, "q_id").getOrElse(""))
      .toSeq
      .filter(_._1.nonEmpty)
      .sortBy(_._1)
      .map { case (qId, rows) =>
        val title = rows.flatMap(r => s(r, "q_title").orElse(s(r, "q_name"))).headOption.getOrElse(s"Questionnaire/$qId")
        val qCode = rows.flatMap(r => s(r, "q_code")).headOption
        val qCodeSystem = rows.flatMap(r => s(r, "q_code_system")).headOption
        val entries = rows
          .filter(r => s(r, "question_id").nonEmpty && !s(r, "item_type").contains("group"))
          .groupBy(r => s(r, "question_id").get)
          .toSeq
          .sortBy(_._1)
          .map { case (linkId, qRows) =>
            val r = qRows.head
            entryFor(linkId, s(r, "text_def").getOrElse(linkId), title,
              s(r, "item_type").flatMap(itemDatatype).getOrElse("string"),
              s(r, "required").contains("true"),
              s"Questionnaire/$qId item $linkId" + s(r, "item_type").map(t => s" (type $t)").getOrElse(""))
          }
        CodeDictionary(
          title = title,
          description = s"Questions of the $title questionnaire (Questionnaire/$qId" +
            qCode.map(c => s", code ${qCodeSystem.map(sys => s"$sys|").getOrElse("")}$c").getOrElse("") +
            "). Dataset rows whose question_code is one of these codes hold its answers.",
          entries = entries
        )
      }

    val definedIds = definitions.flatMap(s(_, "q_id")).toSet
    val undefined: Seq[CodeDictionary] = answered
      .filter(r => !s(r, "q_id").exists(definedIds.contains))
      .groupBy(r => s(r, "q_id").getOrElse("unknown"))
      .toSeq
      .sortBy(_._1)
      .map { case (qId, rows) =>
        val title = s"Questionnaire/$qId"
        val entries = rows.groupBy(r => s(r, "question_id").get).toSeq.sortBy(_._1).map { case (linkId, qRows) =>
          entryFor(linkId, qRows.flatMap(s(_, "text_resp")).headOption.getOrElse(linkId), title,
            AbacusDictionaries.mergeKinds(qRows.flatMap(s(_, "kind"))), required = false,
            s"QuestionnaireResponse item $linkId, no Questionnaire definition found")
        }
        CodeDictionary(
          title = title,
          description = s"Answered questions referring to $title, whose definition is not on the FHIR server; " +
            "described from the responses. Dataset rows whose question_code is one of these codes hold its answers.",
          entries = entries
        )
      }

    val dictionaries = defined ++ undefined
    if (undefined.nonEmpty) {
      logger.warn(s"No Questionnaire definition for: ${undefined.map(_.title).mkString(", ")}; described from the responses.")
    }

    val questionCodes: Map[String, String] = dictionaries.flatMap(_.entries.map(e => e.code -> e.title)).toMap

    val baseStats = computeDatasetStats(
      finalProfileDf = data,
      rawPatients = rawPat,
      rawResources = Seq(rawQR, rawQ, rawPat),
      vocabularies = Map.empty,
      dateSourceDf = Some(rawQR),
      dateColumn = Some("authored"),
      patientIdColumn = "pid"
    )

    val allVocabularies =
      if (questionCodes.nonEmpty) vocabularies + (QuestionCodesVocabId -> questionCodes) else vocabularies

    val stats = baseStats.copy(
      vocabularies = allVocabularies,
      columnToVocabId = if (questionCodes.nonEmpty) Map("question_code" -> QuestionCodesVocabId) else Map.empty,
      columnDescriptions = Map(
        "pid" -> "Participant identifier (Patient.identifier, else Patient.id).",
        "question_code" -> ("Code (linkId) of the answered question. The questions are described in the " +
          "question_codes vocabulary of this data dictionary."),
        "question_text" -> "Text of the answered question.",
        "question_answer" -> ("Answer to the question: the code of the chosen option for coded questions (labels in " +
          "the question's value set), otherwise the value itself (numbers without unit)."),
        "date" -> "Date and time the questionnaire was answered (QuestionnaireResponse.authored)."
      ),
      dictionaries = dictionaries
    )

    logger.info(s"Abacus survey: ${dictionaries.size} questionnaire(s), ${questionCodes.size} question(s), " +
      s"${stats.recordCount} row(s) -> $subFolder")
    (data, stats, subFolder)
  }
}
