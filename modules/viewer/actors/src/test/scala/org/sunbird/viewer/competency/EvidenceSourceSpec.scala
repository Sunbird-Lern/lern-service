package org.sunbird.viewer.competency

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.keys.JsonKey
import org.sunbird.request.RequestContext
import org.sunbird.response.Response

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Which `source_type` a completion is recorded under, through CompetencyService and the real ledger. */
class EvidenceSourceSpec extends AnyFlatSpec with Matchers {

  private val fw = "fw_health_competency"
  private val learner = "user-1"

  private val framework =
    """{"result":{"framework":{"identifier":"fw_health_competency","objectType":"CompetencyFramework",
       "categories":[{"code":"competency","terms":[
         {"code":"area","children":[
           {"code":"comp-1","children":[{"code":"a"},{"code":"b"}]},
           {"code":"comp-2","children":[{"code":"c"},{"code":"d"}]}]}]}]}}}"""

  private val skillTags = Map("lp-1" -> List("a", "b"), "course-1" -> List("c"))

  private class InMemoryCassandra extends InvocationHandler {
    val rows = mutable.LinkedHashMap[List[AnyRef], util.Map[String, AnyRef]]()

    override def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef = m.getName match {
      case "insertRecord" if args.length == 4 =>
        val values = args(2).asInstanceOf[util.Map[String, AnyRef]]
        rows(List("userid", "skillid", "evidenceid").map(values.get)) = new util.HashMap[String, AnyRef](values)
        new Response()
      case "getRecords" if args.length == 5 =>
        val filter = args(2).asInstanceOf[util.Map[String, AnyRef]].asScala
        val found = if (args(1) == CompetencyDao.EVIDENCE_TABLE)
          rows.values.filter(r => filter.forall { case (k, v) => r.get(k) == v }).toList else Nil
        val r = new Response()
        r.put(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]](found.asJava))
        r
      case "updateRecordV2" =>
        val select = args(2).asInstanceOf[util.Map[String, AnyRef]]
        rows.get(List("userid", "skillid", "evidenceid").map(select.get))
          .foreach(_.putAll(args(3).asInstanceOf[util.Map[String, AnyRef]]))
        new Response()
      case other => throw new UnsupportedOperationException(s"not faked: $other")
    }
  }

  private def newService(): (CompetencyService, InMemoryCassandra) = {
    CompetencyFrameworkUtil.invalidate("")
    val store = new InMemoryCassandra
    val ops = Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[CassandraOperation]), store)
      .asInstanceOf[CassandraOperation]
    val service = new CompetencyService(ops, "sunbird_courses") {
      override protected def newFrameworkUtil(dao: CompetencyDao): CompetencyFrameworkUtil =
        new CompetencyFrameworkUtil(dao.readRoleSkills) {
          override protected def fetchFramework(frameworkId: String): String = framework
          override def claimsOf(nodeIds: List[String], skillField: String, ctx: RequestContext): Map[String, List[String]] =
            nodeIds.flatMap(id => skillTags.get(id).map(id -> _)).toMap
        }
    }
    (service, store)
  }

  private def sources(store: InMemoryCassandra): List[(String, String, String, String)] =
    store.rows.values.map(r => (r.get("skillid").toString, r.get("source_type").toString,
      r.get("source_id").toString, r.get("batchid").toString)).toList.sorted

  "completing a Learning Path" should "record its own skills as LEARNING_PATH evidence" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "lp-1", "batch-1", isRoot = true, 1000L, null)

    sources(store) shouldBe List(
      ("a", SourceType.LEARNING_PATH, "lp-1", "batch-1"),
      ("b", SourceType.LEARNING_PATH, "lp-1", "batch-1"))
    s.heldSkills(learner, null) shouldBe Set("a", "b")
  }

  it should "not add a second row when the completion is replayed" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "lp-1", "batch-1", isRoot = true, 1000L, null)
    s.onNodeCompleted(learner, fw, "lp-1", "batch-1", isRoot = true, 2000L, null)

    store.rows.size shouldBe 2
  }

  "completing a course" should "record its skills as COURSE evidence" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "course-1", "batch-1:course-1", isRoot = false, 1000L, null)

    sources(store) shouldBe List(("c", SourceType.COURSE, "course-1", "batch-1:course-1"))
  }

  "a revoked completion" should "stay revoked when the completion is credited again later" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "course-1", "batch-1:course-1", isRoot = false, 1000L, null)
    val id = store.rows.values.head.get("evidenceid").toString
    s.revokeEvidence(learner, "c", id, "wrong mapping", null)
    s.onNodeCompleted(learner, fw, "course-1", "batch-1:course-1", isRoot = false, 5000L, null)

    store.rows.size shouldBe 1
    s.heldSkills(learner, null) shouldBe Set.empty
  }

  it should "not be overwritten by a replay of the same credit" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "course-1", "batch-1:course-1", isRoot = false, 1000L, null)
    val id = store.rows.values.head.get("evidenceid").toString
    s.revokeEvidence(learner, "c", id, "wrong mapping", null)
    s.onNodeCompleted(learner, fw, "course-1", "batch-1:course-1", isRoot = false, 1000L, null)

    store.rows.values.head.get("revoked") shouldBe java.lang.Boolean.TRUE
    store.rows.values.head.get("revoked_reason") shouldBe "wrong mapping"
  }

  it should "still be earned again in another batch" in {
    val (s, _) = newService()
    s.onNodeCompleted(learner, fw, "course-1", "batch-1:course-1", isRoot = false, 1000L, null)
    s.revokeEvidence(learner, "c", s.profileWithEvidence(learner, null).head._2.head.evidenceId, "wrong", null)
    s.onNodeCompleted(learner, fw, "course-1", "batch-2:course-1", isRoot = false, 2000L, null)

    s.heldSkills(learner, null) shouldBe Set("c")
  }
}
