package srdc.stage.util

import org.apache.jena.rdf.model.{Model, ModelFactory, RDFNode, Resource}
import org.apache.jena.riot.{Lang, RDFDataMgr}
import org.apache.jena.vocabulary.{DCAT, RDF}
import srdc.stage.vocab.CSVW

import java.io.{ByteArrayOutputStream, FileOutputStream}
import java.nio.charset.StandardCharsets
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Using

/**
 * Utility object for handling RDF serialization and file output operations.
 */
object RdfUtils {

  private val RecordTypes: Seq[Resource] = Seq(DCAT.Catalog, DCAT.Dataset, DCAT.Distribution, CSVW.TableGroup)

  /**
   * Writes the given Jena RDF Model to a file in Turtle (TTL) format.
   * Uses automatic resource management to ensure the output stream is safely closed.
   *
   * @param path  The output file path (e.g., "output/Catalog.ttl")
   * @param model The Jena Model containing the RDF graph to be written
   */
  def writeTurtle(path: String, model: Model): Unit =
    Using.resource(new FileOutputStream(path)) { out =>
      out.write(toTurtle(model).getBytes(StandardCharsets.UTF_8))
    }

  // Record's own subject first: the FDP labels it by the first dct:title
  def toTurtle(model: Model): String = {
    val roots = model.listSubjects().asScala.toList.filter { s =>
      RecordTypes.exists(t => model.contains(s, RDF.`type`, t)) && !model.contains(null, null, s: RDFNode)
    }
    if (roots.size != 1) return plainTurtle(model)

    val head = ModelFactory.createDefaultModel()
    val reached = mutable.Set.empty[Resource]
    val queue = mutable.Queue[Resource](roots.head)
    while (queue.nonEmpty) {
      val subject = queue.dequeue()
      if (reached.add(subject)) {
        model.listStatements(subject, null, null: RDFNode).asScala.foreach { st =>
          head.add(st)
          if (st.getObject.isAnon) queue.enqueue(st.getObject.asResource())
        }
      }
    }
    val tail = model.difference(head)
    if (tail.isEmpty) return plainTurtle(model)

    val headBlanks = reached.filter(_.isAnon)
    val shared = tail.listStatements().asScala.exists { st =>
      headBlanks.contains(st.getSubject) || (st.getObject.isAnon && headBlanks.contains(st.getObject.asResource()))
    }
    if (shared) return plainTurtle(model)

    head.setNsPrefixes(model.getNsPrefixMap)
    tail.setNsPrefixes(model.getNsPrefixMap)
    val rest = plainTurtle(tail).linesWithSeparators.dropWhile(l => l.trim.isEmpty || l.startsWith("@prefix")).mkString
    plainTurtle(head) + System.lineSeparator() + rest
  }

  private def plainTurtle(model: Model): String = {
    val out = new ByteArrayOutputStream()
    RDFDataMgr.write(out, model, Lang.TURTLE)
    out.toString(StandardCharsets.UTF_8)
  }
}
