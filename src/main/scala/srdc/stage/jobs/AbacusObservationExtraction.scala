package srdc.stage.jobs

import io.onfhir.spark.SparkOnFhir
import io.onfhir.spark.SparkOnFhirConversions._
import org.apache.spark.sql.functions._
import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.slf4j.{Logger, LoggerFactory}
import srdc.stage.config.AppConfig
import srdc.stage.rdf.{CodeDictionary, ColumnInfo, DatasetStats, DictionaryEntry, MetadataUserInput}

case class AbacusCategory(key: String, title: String, prefix: String, readingLabel: String, summary: String,
                          codes: Seq[String], keywords: Seq[String] = Seq.empty, wide: Boolean = true,
                          unitColumn: Boolean = false) {
  def slug: String = key.replace('_', '-')
}

object AbacusCategories {
  val known: Seq[AbacusCategory] = Seq(
    AbacusCategory("body_metrics", "Body Metrics", "body_metric", "body measurement",
      "Body measurements (waist circumference, weight, height, BMI)",
      Seq("56086-2", "8280-0", "29463-7", "8302-2", "39156-5"), Seq("body metrics", "anthropometry"), wide = false,
      unitColumn = true),
    AbacusCategory("daily_routine", "Daily Routine", "routine_event", "routine event",
      "Daily routine events (wake-up, meal, work and light-off times)", Seq("routine-events"), Seq("daily routine")),
    AbacusCategory("digit_span", "Digit Span", "digit_span", "Digit Span result",
      "Digit Span assessment results", Seq("digit-span-assessment"), Seq("cognitive test", "working memory")),
    AbacusCategory("fall_report", "Fall Report", "fall_report", "fall report item",
      "Fall reports (fall type, date, location, activity before the fall, injury severity)", Seq("fall-report"),
      Seq("falls")),
    AbacusCategory("gps", "GPS", "gps", "GPS reading", "GPS readings", Seq("gps"), Seq("mobility", "location")),
    AbacusCategory("pasmo", "PaSMO", "pasmo", "PaSMO result", "PaSMO test results", Seq("pasmo"),
      Seq("cognitive test", "memory")),
    AbacusCategory("pvt", "Psychomotor Vigilance Test", "pvt", "PVT result",
      "Psychomotor Vigilance Test results", Seq("pvt"), Seq("cognitive test", "attention")),
    AbacusCategory("spatial_memory", "Spatial Memory Test", "spatial_memory", "Spatial Memory Test result",
      "Spatial Memory Test results", Seq("spatial-memory-test"), Seq("cognitive test", "spatial memory")),
    AbacusCategory("stroop", "Stroop Test", "stroop", "Stroop Test result",
      "Stroop Test results", Seq("stroop-test"), Seq("cognitive test", "executive function")),
    AbacusCategory("word_recall", "Word Recall Test", "word_recall", "Word Recall Test result",
      "Word Recall Test results", Seq("word-recall-test"), Seq("cognitive test", "memory"))
  )

  val all: AbacusCategory = AbacusCategory("all", "Observations", "observation", "reading", "Observations", Seq.empty,
    wide = false)

  def of(obsCode: String, obsDisplay: Option[String]): AbacusCategory =
    known.find(_.codes.contains(obsCode)).getOrElse {
      val key = AbacusDictionaries.vocabId(obsCode)
      val name = obsDisplay.getOrElse(obsCode)
      AbacusCategory(key, name, key, s"$name reading", s"$name observations", Seq(obsCode))
    }
}

object AbacusObservationExtraction extends BaseExtraction {
  override protected val logger: Logger = LoggerFactory.getLogger(getClass)

  val SubFolder = "abacus_observation"

  def wideColumnName(prefix: String, code: String): String = {
    val name = AbacusDictionaries.vocabId(code)
    if (name == "pid" || name == "date") s"${prefix}_$name" else name
  }

  private def valueColumns(p: String): Seq[Column] = {
    val qty = AbacusDictionaries.plainNumber(col(s"${p}_qty"))
    Seq(
      coalesce(
        col(s"${p}_cc_code"), col(s"${p}_cc_disp"),
        when(col(s"${p}_qty").isNotNull, qty),
        col(s"${p}_int").cast("string"), col(s"${p}_bool").cast("string"), col(s"${p}_dt"), col(s"${p}_str")
      ).as("value"),
      when(col(s"${p}_cc_code").isNotNull, lit("coded"))
        .when(col(s"${p}_qty").isNotNull, lit("double"))
        .when(col(s"${p}_int").isNotNull, lit("integer"))
        .when(col(s"${p}_bool").isNotNull, lit("boolean"))
        .when(col(s"${p}_dt").isNotNull, lit("dateTime"))
        .when(col(s"${p}_str").isNotNull, lit("string"))
        .as("kind"),
      coalesce(col(s"${p}_unit_code"), col(s"${p}_unit")).as("unit"),
      col(s"${p}_cc_code").as("value_code"),
      col(s"${p}_cc_disp").as("value_display")
    )
  }

  def extractReadings(rawObs: DataFrame, rawPat: DataFrame)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): DataFrame = {
    import spark.implicits._

    val root = rawObs
      .fcolumn("id", "obs_id")
      .fcolumn("subject.getReferenceKey(Patient)", "patient_uuid")
      .fcolumn("effectiveDateTime", "date", "string")
      .fcolumn("code.coding.system.first()", "obs_system")
      .fcolumn("code.coding.code.first()", "obs_code")
      .fcolumn("code.coding.display.first()", "obs_display")
      .fcolumn("valueQuantity.value", "r_qty")
      .fcolumn("valueQuantity.unit", "r_unit")
      .fcolumn("valueQuantity.code", "r_unit_code")
      .fcolumn("valueInteger", "r_int")
      .fcolumn("valueBoolean", "r_bool")
      .fcolumn("valueDateTime", "r_dt", "string")
      .fcolumn("valueString", "r_str")
      .fcolumn("valueCodeableConcept.coding.code.first()", "r_cc_code")
      .fcolumn("valueCodeableConcept.coding.display.first()", "r_cc_disp")
      .extract()
      .select(Seq(
        $"obs_id", $"patient_uuid", $"date",
        $"obs_system", $"obs_code", $"obs_display",
        $"obs_system".as("reading_system"), $"obs_code".as("reading_code"),
        lit(false).as("is_component"),
        coalesce($"obs_display", $"obs_code").as("text")
      ) ++ valueColumns("r"): _*)

    val components = rawObs
      .where("component IS NOT NULL")
      .fcolumn("id", "obs_id")
      .fcolumn("subject.getReferenceKey(Patient)", "patient_uuid")
      .fcolumn("effectiveDateTime", "date", "string")
      .fcolumn("code.coding.system.first()", "obs_system")
      .fcolumn("code.coding.code.first()", "obs_code")
      .fcolumn("code.coding.display.first()", "obs_display")
      .fforEach("component", comp =>
        comp
          .fcolumn("code.coding.system.first()", "comp_system")
          .fcolumn("code.coding.code.first()", "comp_code")
          .fcolumn("code.coding.display.first()", "comp_display")
          .fcolumn("valueQuantity.value", "c_qty")
          .fcolumn("valueQuantity.unit", "c_unit")
          .fcolumn("valueQuantity.code", "c_unit_code")
          .fcolumn("valueInteger", "c_int")
          .fcolumn("valueBoolean", "c_bool")
          .fcolumn("valueDateTime", "c_dt", "string")
          .fcolumn("valueString", "c_str")
          .fcolumn("valueCodeableConcept.coding.code.first()", "c_cc_code")
          .fcolumn("valueCodeableConcept.coding.display.first()", "c_cc_disp")
      )
      .extract()
      .select(Seq(
        $"obs_id", $"patient_uuid", $"date",
        $"obs_system", $"obs_code", $"obs_display",
        $"comp_system".as("reading_system"), $"comp_code".as("reading_code"),
        lit(true).as("is_component"),
        coalesce($"comp_display", $"comp_code").as("text")
      ) ++ valueColumns("c"): _*)

    root.unionByName(components)
      .where($"value".isNotNull && $"reading_code".isNotNull && $"obs_code".isNotNull)
      .join(AbacusDictionaries.patientIdMap(rawPat), Seq("patient_uuid"), "left")
      .withColumn("pid", coalesce($"pid", $"patient_uuid"))
      .drop("patient_uuid")
  }

  private def str(r: Row, f: String): Option[String] = Option(r.getAs[Any](f)).map(_.toString).filter(_.trim.nonEmpty)

  private def baseStats(data: DataFrame, rawObs: DataFrame, rawPat: DataFrame)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): DatasetStats =
    computeDatasetStats(
      finalProfileDf = data,
      rawPatients = rawPat,
      rawResources = Seq(rawObs, rawPat),
      vocabularies = Map.empty,
      dateSourceDf = Some(rawObs),
      dateColumn = Some("effectiveDateTime"),
      patientIdColumn = "pid"
    )

  private def buildLongDataset(category: AbacusCategory, qualify: Boolean, readings: DataFrame, rawObs: DataFrame,
                               rawPat: DataFrame, subFolder: String)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): (DataFrame, DatasetStats, String) = {
    val prefix = category.prefix
    val label = category.readingLabel
    val codeColumn = s"${prefix}_code"
    val textColumn = s"${prefix}_text"
    val valueColumn = s"${prefix}_value"
    val unitColumn = s"${prefix}_unit"
    val codesVocabId = s"${prefix}_codes"

    val coded = readings.withColumn("code",
      when(col("is_component") && lit(qualify), concat_ws("/", col("obs_code"), col("reading_code")))
        .when(col("is_component"), col("reading_code"))
        .otherwise(col("obs_code")))

    val data = coded.select(
      Seq(col("pid"), col("code").as(codeColumn), col("text").as(textColumn), col("value").as(valueColumn)) ++
        (if (category.unitColumn) Seq(col("unit").as(unitColumn)) else Seq.empty) :+ col("date"): _*)
      .orderBy("pid", "date", codeColumn)

    val described: Seq[Row] = coded
      .select("obs_system", "obs_code", "obs_display", "code", "text", "reading_system",
        "reading_code", "kind", "unit", "value_code", "value_display")
      .distinct()
      .collect()
      .toSeq

    def valueSetId(code: String): String = AbacusDictionaries.vocabId(s"${prefix}_$code")

    val valueSets: Map[String, Map[String, String]] = described
      .groupBy(r => str(r, "code").getOrElse(""))
      .flatMap { case (code, rows) =>
        val options = rows.flatMap(r => str(r, "value_code").map(c => c -> str(r, "value_display").getOrElse(c))).toMap
        if (code.nonEmpty && options.nonEmpty) Some(valueSetId(code) -> options) else None
      }

    val dictionaries: Seq[CodeDictionary] = described
      .groupBy(r => str(r, "obs_code").getOrElse(""))
      .toSeq
      .filter(_._1.nonEmpty)
      .sortBy(_._1)
      .map { case (obsCode, rows) =>
        val obsDisplay = rows.flatMap(str(_, "obs_display")).headOption.getOrElse(obsCode)
        val obsSystem = rows.flatMap(str(_, "obs_system")).headOption
        val entries = rows.groupBy(r => str(r, "code").getOrElse("")).toSeq.filter(_._1.nonEmpty).sortBy(_._1)
          .map { case (code, cRows) =>
            val title = cRows.flatMap(str(_, "text")).headOption.getOrElse(code)
            val unit = cRows.flatMap(str(_, "unit")).headOption
            val kinds = cRows.flatMap(str(_, "kind")).map(k => if (k == "coded") "string" else k)
            val readingSystem = cRows.flatMap(str(_, "reading_system")).headOption.getOrElse("")
            val readingCode = cRows.flatMap(str(_, "reading_code")).headOption.getOrElse(code)
            val ownValue = code == obsCode
            val vsId = valueSetId(code)
            val isCoded = valueSets.contains(vsId)
            DictionaryEntry(
              code = code,
              title = title,
              description = (if (ownValue && title == obsDisplay) s"$title, the observation's own value"
                else if (ownValue) s"$title, the own value of the $obsDisplay observation"
                else s"$title, a component of the $obsDisplay observation") +
                unit.map(u => s"; quantities are given as numbers in $u").getOrElse("") +
                (if (isCoded) s"; coded, $valueColumn holds the code (labels in its value set)" else "") +
                s". Source code: ${if (readingSystem.nonEmpty) s"$readingSystem|" else ""}$readingCode.",
              datatype = if (isCoded) "string" else AbacusDictionaries.mergeKinds(kinds),
              unit = unit,
              propertyUrl = AbacusDictionaries.standardConceptIri(readingSystem, readingCode),
              valueSetId = if (isCoded) Some(vsId) else None
            )
          }
        CodeDictionary(
          title = obsDisplay,
          description = s"Codes of the $obsDisplay observation " +
            s"(Observation.code ${obsSystem.map(sys => s"$sys|").getOrElse("")}$obsCode). Dataset rows whose " +
            s"$codeColumn is one of these codes hold its values.",
          entries = entries
        )
      }

    val codes: Map[String, String] = dictionaries.flatMap(_.entries.map(e => e.code -> e.title)).toMap
    val vocabularies = if (codes.nonEmpty) valueSets + (codesVocabId -> codes) else valueSets

    val codeDescription =
      if (qualify)
        s"Code of the $label: the Observation code for an observation's own value, " +
          "'observation code/component code' for a component. The codes are described in the " +
          s"$codesVocabId vocabulary of this data dictionary."
      else
        s"Code of the $label: the Observation code for the observation's own value, the component code " +
          s"for a component. The codes are described in the $codesVocabId vocabulary of this data dictionary."

    val stats = baseStats(data, rawObs, rawPat).copy(
      vocabularies = vocabularies,
      columnToVocabId = if (codes.nonEmpty) Map(codeColumn -> codesVocabId) else Map.empty,
      columnDescriptions = Map(
        "pid" -> "Participant identifier (Patient.identifier, else Patient.id).",
        codeColumn -> codeDescription,
        textColumn -> s"Name of the $label (display of its code).",
        valueColumn -> (s"Value of the $label: the code for coded values (labels in the value set), the number " +
          "for quantities (unit in the data dictionary), otherwise the value itself."),
        "date" -> s"Date and time of the $label (Observation.effectiveDateTime)."
      ) ++ (if (category.unitColumn) Map(unitColumn -> (s"Unit of the $label value (UCUM code of " +
        "Observation.valueQuantity, else its unit text); empty for values that are not quantities.")) else Map.empty),
      dictionaries = dictionaries
    )

    logger.info(s"Abacus ${category.key} (long): ${dictionaries.size} observation type(s), ${codes.size} code(s), " +
      s"${stats.recordCount} row(s) -> $subFolder")
    (data, stats, subFolder)
  }

  private def buildWideDataset(category: AbacusCategory, readings: DataFrame, rawObs: DataFrame, rawPat: DataFrame,
                               subFolder: String)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): (DataFrame, DatasetStats, String) = {
    val prefix = category.prefix
    val label = category.readingLabel

    val described: Seq[Row] = readings
      .select("obs_system", "obs_code", "obs_display", "is_component", "reading_system", "reading_code", "text",
        "kind", "unit", "value_code", "value_display")
      .distinct()
      .collect()
      .toSeq

    val columnOf: Map[String, String] = described.flatMap(str(_, "reading_code")).distinct
      .map(code => code -> wideColumnName(prefix, code)).toMap
    columnOf.groupBy(_._2).filter(_._2.size > 1).foreach { case (name, codes) =>
      logger.warn(s"Abacus ${category.key}: codes ${codes.keys.toSeq.sorted.mkString(", ")} share the column $name")
    }
    val columns: Seq[String] = columnOf.values.toSeq.distinct.sorted

    val data = readings
      .withColumn("column", element_at(typedLit(columnOf), col("reading_code")))
      .groupBy("obs_id", "pid", "date")
      .pivot("column", columns)
      .agg(first(col("value"), ignoreNulls = true))
      .select((Seq("pid", "date") ++ columns).map(col): _*)
      .orderBy("pid", "date")

    val byColumn: Map[String, Seq[Row]] = described.groupBy(r => str(r, "reading_code").map(columnOf).getOrElse(""))

    val valueSets: Map[String, Map[String, String]] = byColumn.flatMap { case (column, rows) =>
      val options = rows.flatMap(r => str(r, "value_code").map(c => c -> str(r, "value_display").getOrElse(c))).toMap
      if (column.nonEmpty && options.nonEmpty) Some(AbacusDictionaries.vocabId(s"${prefix}_$column") -> options) else None
    }

    val perColumn: Seq[(String, ColumnInfo, String, Option[String])] = columns.map { column =>
      val rows = byColumn.getOrElse(column, Seq.empty)
      val code = rows.flatMap(str(_, "reading_code")).headOption.getOrElse(column)
      val title = rows.flatMap(str(_, "text")).headOption.getOrElse(code)
      val unit = rows.flatMap(str(_, "unit")).headOption
      val system = rows.flatMap(str(_, "reading_system")).headOption.getOrElse("")
      val obsDisplay = rows.flatMap(r => str(r, "obs_display").orElse(str(r, "obs_code"))).headOption.getOrElse(category.title)
      val ownValue = rows.exists(r => !str(r, "is_component").contains("true"))
      val vsId = AbacusDictionaries.vocabId(s"${prefix}_$column")
      val isCoded = valueSets.contains(vsId)
      val datatype = if (isCoded) "string" else AbacusDictionaries.mergeKinds(rows.flatMap(str(_, "kind")))
      val description =
        (if (ownValue) s"$title, the own value of the $obsDisplay observation"
          else s"$title, a component of the $obsDisplay observation") +
          unit.map(u => s"; quantities are given as numbers in $u").getOrElse("") +
          (if (isCoded) s"; coded, the column holds the code (labels in the $vsId value set)" else "") +
          s". Source code: ${if (system.nonEmpty) s"$system|" else ""}$code."
      (column, ColumnInfo(title, datatype, unit, AbacusDictionaries.standardConceptIri(system, code)), description,
        if (isCoded) Some(vsId) else None)
    }

    val stats = baseStats(data, rawObs, rawPat).copy(
      vocabularies = valueSets,
      columnToVocabId = perColumn.collect { case (column, _, _, Some(vsId)) => column -> vsId }.toMap,
      columnDescriptions = Map(
        "pid" -> "Participant identifier (Patient.identifier, else Patient.id).",
        "date" -> s"Date and time of the $label (Observation.effectiveDateTime)."
      ) ++ perColumn.map { case (column, _, description, _) => column -> description },
      columnInfo = Map(
        "pid" -> ColumnInfo("Participant identifier", "string"),
        "date" -> ColumnInfo("Date and time", "dateTime")
      ) ++ perColumn.map { case (column, info, _, _) => column -> info },
      dictionaries = Seq.empty
    )

    logger.info(s"Abacus ${category.key} (wide): ${columns.size} column(s), ${valueSets.size} value set(s), " +
      s"${stats.recordCount} row(s) -> $subFolder")
    (data, stats, subFolder)
  }

  private def loadObservations(appConfig: AppConfig)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): DataFrame =
    sparkOnFhir.load(s"Observation?_searchafter${buildDateFilter(appConfig, "date")}").cache()

  override def extractDataAndStats(appConfig: AppConfig, staticMetadata: MetadataUserInput)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): (DataFrame, DatasetStats, String) = {
    val rawObs = loadObservations(appConfig)
    val rawPat = loadPatients()
    buildLongDataset(AbacusCategories.all, qualify = true, extractReadings(rawObs, rawPat).cache(), rawObs, rawPat, SubFolder)
  }

  override def extractDatasets(appConfig: AppConfig, staticMetadata: MetadataUserInput)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): Seq[(DataFrame, DatasetStats, String, MetadataUserInput)] = {
    import spark.implicits._
    val rawObs = loadObservations(appConfig)
    val rawPat = loadPatients()
    val readings = extractReadings(rawObs, rawPat).cache()

    val present: Seq[(String, Option[String])] = readings
      .select("obs_code", "obs_display").distinct().collect().toSeq
      .map(r => r.getAs[String]("obs_code") -> Option(r.getAs[String]("obs_display")))
      .groupBy(_._1).toSeq.map { case (code, ds) => code -> ds.flatMap(_._2).headOption }

    val categories: Seq[(AbacusCategory, Seq[String])] = present
      .groupBy { case (code, display) => AbacusCategories.of(code, display) }
      .toSeq
      .map { case (category, codes) => category -> codes.map(_._1).sorted }
      .sortBy(_._1.key)

    if (staticMetadata.dataset.existing.contains(true)) {
      logger.info("Existing Dataset given: each category's data dictionary (CSVW) is attached to it.")
    }
    logger.info(s"Abacus observations: ${categories.size} categories: ${categories.map(_._1.key).mkString(", ")}")

    categories.map { case (category, codes) =>
      val catReadings = readings.where($"obs_code".isin(codes: _*))
      val catObs = rawObs.where(arrays_overlap(col("code.coding.code"), array(codes.map(lit): _*)))
      val folder = s"$SubFolder/${category.key}"
      val (data, stats, _) =
        if (category.wide) buildWideDataset(category, catReadings, catObs, rawPat, folder)
        else buildLongDataset(category, qualify = codes.size > 1, catReadings, catObs, rawPat, folder)
      (data, stats.copy(csvwTitle = Some(category.title),
        csvwUrl = staticMetadata.distribution.accessURL.map(u => s"${u.stripSuffix("/")}/${category.slug}")),
        folder, staticMetadata)
    }
  }
}
