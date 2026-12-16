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

  private val skillTags = Map("lp-1" -> List("a", "b"), "course-1" -> List("c"), "eval-1" -> List("a", "d"),
    "course-2" -> List("d"))
  private val categories = Map("lp-1" -> "Learning Path", "course-1" -> "Course", "eval-1" -> "Evaluation Course")

  private class InMemoryCassandra extends InvocationHandler {
    val rows = mutable.LinkedHashMap[List[AnyRef], util.Map[String, AnyRef]]()
    val attempts = mutable.ListBuffer[util.Map[String, AnyRef]]()

    override def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef = m.getName match {
      case "insertRecord" if args.length == 4 =>
        val values = args(2).asInstanceOf[util.Map[String, AnyRef]]
        rows(List("userid", "skillid", "evidenceid").map(values.get)) = new util.HashMap[String, AnyRef](values)
        new Response()
      case "getRecords" if args.length == 5 =>
        val filter = args(2).asInstanceOf[util.Map[String, AnyRef]].asScala
        val table = if (args(1) == CompetencyDao.EVIDENCE_TABLE) rows.values.toList
          else if (args(1) == CompetencyDao.ASSESSMENT_TABLE) attempts.toList else Nil
        val found = table.filter(r => filter.forall { case (k, v) => r.get(k) == v })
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
          override def categoryOf(nodeId: String, ctx: RequestContext): Option[String] = categories.get(nodeId)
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

  "completing an Evaluation Course" should "record nothing, since its skills are earned by score" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "eval-1", "batch-1:eval-1", isRoot = false, 1000L, null)

    store.rows shouldBe empty
    s.heldSkills(learner, null) shouldBe Set.empty
  }

  "a course whose category cannot be read" should "credit nothing rather than risk crediting an assessment" in {
    val (s, store) = newService()
    s.onNodeCompleted(learner, fw, "course-2", "batch-1:course-2", isRoot = false, 1000L, null)

    store.rows shouldBe empty
  }

  "attemptedQuestionSets" should "list the question sets attempted in that course batch only" in {
    val (s, store) = newService()
    def attempt(course: String, batch: String, qs: String) = store.attempts += new util.HashMap[String, AnyRef]() {{
      put("user_id", learner); put("collection_id", course); put("context_id", batch); put("content_id", qs)
    }}
    attempt("course-1", "batch-1", "qs-1"); attempt("course-1", "batch-1", "qs-1")
    attempt("course-1", "batch-2", "qs-2"); attempt("course-3", "batch-1", "qs-3")

    s.attemptedQuestionSets(learner, "course-1", "batch-1", null) shouldBe List("qs-1")
  }
}
