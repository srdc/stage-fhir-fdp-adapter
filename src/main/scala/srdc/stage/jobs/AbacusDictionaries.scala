package srdc.stage.jobs

import io.onfhir.spark.SparkOnFhir
import io.onfhir.spark.SparkOnFhirConversions._
import org.apache.spark.sql.functions._
import org.apache.spark.sql.{Column, DataFrame, SparkSession}

object AbacusDictionaries {
  def patientIdMap(rawPat: DataFrame)(implicit spark: SparkSession, sparkOnFhir: SparkOnFhir): DataFrame = {
    import spark.implicits._
    rawPat
      .fcolumn("id", "patient_uuid")
      .fcolumn("identifier[0].value", "patient_identifier")
      .extract()
      .withColumn("pid", coalesce($"patient_identifier", $"patient_uuid"))
      .select($"patient_uuid", $"pid")
  }

  def plainNumber(c: Column): Column =
    regexp_replace(regexp_replace(c.cast("string"), "(\\.[0-9]*?)0+$", "$1"), "\\.$", "")

  def vocabId(raw: String): String =
    raw.toLowerCase.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "")

  def standardConceptIri(system: String, code: String): Option[String] =
    Option(system).map(_.trim.stripSuffix("/")).collect {
      case "http://loinc.org" => s"http://loinc.org/$code"
      case "http://snomed.info/sct" => s"http://snomed.info/id/$code"
    }

  def mergeKinds(kinds: Seq[String]): String = {
    val k = kinds.filter(_ != null).distinct
    if (k.isEmpty) "string"
    else if (k.size == 1) k.head
    else if (k.forall(Set("integer", "double").contains)) "double"
    else "string"
  }
}
