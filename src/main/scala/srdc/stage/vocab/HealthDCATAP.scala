package srdc.stage.vocab

import org.apache.jena.rdf.model.{ModelFactory, Property}

object HealthDCATAP {
  private final val m = ModelFactory.createDefaultModel()
  final val NS = "https://data.health.europa.eu/healthdcat-ap/ns/health/"
  final val trustedHealthDataHolder = m.createProperty(NS + "trustedHealthDataHolder")
  final val hdab = m.createProperty(NS + "hdab")
  final val healthTheme = m.createProperty(NS + "healthTheme")
  final val healthCategory = m.createProperty(NS + "healthCategory")
  final val populationCoverage = m.createProperty(NS + "populationCoverage")
  final val hasCodeValues = m.createProperty(NS + "hasCodeValues")
  final val hasCodingSystem = m.createProperty(NS + "hasCodingSystem")
  final val numberOfRecords: Property = m.createProperty(NS + "numberOfRecords")
  final val retentionPeriod: Property = m.createProperty(NS + "retentionPeriod")
  final val maxTypicalAge: Property = m.createProperty(NS + "maxTypicalAge")
  final val minTypicalAge: Property = m.createProperty(NS + "minTypicalAge")
  final val numberOfUniqueIndividuals: Property = m.createProperty(NS + "numberOfUniqueIndividuals")
  final val hasVariables: Property = m.createProperty(NS + "hasVariables")
  final val hasStructuredData: Property = m.createProperty(NS + "hasStructuredData")
  final val analytics: Property = m.createProperty(NS + "analytics")
}
