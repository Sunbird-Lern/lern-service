package org.sunbird.viewer.engine

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.activity.util.CertificateUtil
import org.sunbird.viewer.util.{LpMeta, LpPolicyUtil, NodeMeta}
import org.sunbird.viewer.competency.{CompetencyMeta, CompetencyService}
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.request.RequestContext
import org.sunbird.response.Response

import java.util
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

class LpProgressionEngineSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val ctx = new RequestContext()

  // 2-level LP: crsA under L1, crsB under L2 (ancestors nearest-first, root LAST).
  private val ancestorsOf: String => List[String] = {
    case "crsA" => List("L1", "lp")
    case "crsB" => List("L2", "lp")
    case _      => Nil
  }
  private val trackable = List("crsA", "crsB")

  private def emptyRows: Response = { val r = new Response(); r.put("response", new util.ArrayList[util.Map[String, AnyRef]]()); r }
  private def optionalRows(opt: String*): Response = {
    val row = new util.HashMap[String, AnyRef](); row.put("optional_nodes", opt.toList.asJava)
    row.put("optionality_computed", java.lang.Boolean.TRUE)
    val list = new util.ArrayList[util.Map[String, AnyRef]](); list.add(row)
    val r = new Response(); r.put("response", list); r
  }

  /** Fake transport: records (user, course, batch) instead of messaging/HTTP. */
  private class FakeDispatcher extends EnrolDispatcher {
    val enrolled: ListBuffer[(String, String, String)] = ListBuffer.empty
    override def enrol(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit =
      enrolled += ((userId, courseId, batchId))
  }

  private def engineWith(ops: CassandraOperation, lp: LpPolicyUtil, disp: EnrolDispatcher, cert: CertificateUtil): LpProgressionEngine =
    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, CompetencyService(ops, "ks"))

  /** Records skill credit calls instead of writing evidence. */
  private class RecordingCompetencyService(ops: CassandraOperation) extends CompetencyService(ops, "ks") {
    val credited: ListBuffer[(String, String, String, Boolean)] = ListBuffer.empty
    override def onNodeCompleted(userId: String, frameworkId: String, nodeId: String, batchId: String,
                                 isRoot: Boolean, completedOn: Long, ctx: RequestContext): Unit =
      credited += ((frameworkId, nodeId, batchId, isRoot))
    override def attestedSkills(userId: String, frameworkId: String, courses: List[String],
                                ctx: RequestContext): List[String] = List("a")
  }

  // writeOptionalNodes (updateRecordV2) + writeRootProgress (updateRecordIf, applied unless told otherwise)
  private def stubUpdate(ops: CassandraOperation, rootApplied: Boolean = true): Unit = {
    (ops.updateRecordV2(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: Boolean, _: RequestContext))
      .expects(*, *, *, *, *, *).returns(new Response()).anyNumberOfTimes()
    (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
      .expects(*, *, *, *, *, *, *).returns(rootApplied).anyNumberOfTimes()
  }

  "advance (Strict)" should "open the first level's required course and gate the next level" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    // optional_nodes read -> empty (not yet computed); Strict writes an empty optional set.
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    stubUpdate(ops)
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()

    engineWith(ops, lp, disp, cert).advance("uA", "lp", "bA", trackable, Map(("lp", "bA") -> 0), ancestorsOf, Set.empty, ctx)

    disp.enrolled.toList shouldBe List(("uA", "crsA", "bA:crsA")) // first level's course only; crsB (L2) gated
  }

  "advance" should "skip a waived course and open the next level's course" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    // optional_nodes already = [crsA] -> optionality is 'computed' (non-empty), so ensureOptionality
    // returns immediately; crsA is treated as waived, L1 is complete, L2's crsB opens.
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(optionalRows("crsA")).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Adaptive", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Adaptive").anyNumberOfTimes()
    stubUpdate(ops)

    engineWith(ops, lp, disp, cert).advance("uB", "lp", "bB", trackable, Map(("lp", "bB") -> 0), ancestorsOf, Set.empty, ctx)

    disp.enrolled.toList shouldBe List(("uB", "crsB", "bB:crsB")) // crsA waived -> next required course opens
  }

  "advance" should "mark the LP root complete + fire the cert when all required courses are done" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    // single-course LP; the course is already complete in the snapshot -> root reaches 100%/status=2.
    val oneCourse = List("crsA")
    val statusDone = Map(("crsA", "bD:crsA") -> 2, ("lp", "bD") -> 0) // root not yet complete -> cert fires once
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()
    (lp.isAssessmentCourse(_: String, _: LpMeta)).expects(*, *).returns(false).anyNumberOfTimes() // no assessment courses to band
    stubUpdate(ops)
    (cert.publishCertificateIssueEvent(_: String, _: String, _: String, _: RequestContext)).expects("uD", "lp", "bD", *).once()

    engineWith(ops, lp, disp, cert).advance("uD", "lp", "bD", oneCourse, statusDone, ancestorsOf, Set.empty, ctx)

    disp.enrolled shouldBe empty // nothing left to open; LP root completed
  }

  "advance (course complete from the LP root's consumption)" should "open the next level when the course has no enrolment row" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    stubUpdate(ops)
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()

    // crsA has no child enrolment row (its child batch is missing), but the rollup saw all its leaves complete
    engineWith(ops, lp, disp, cert).advance("uR", "lp", "bR", trackable, Map(("lp", "bR") -> 0), ancestorsOf, Set("crsA"), ctx)

    disp.enrolled.toList shouldBe List(("uR", "crsB", "bR:crsB"))
  }

  it should "complete the LP and issue the certificate" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    stubUpdate(ops)
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()
    (cert.publishCertificateIssueEvent(_: String, _: String, _: String, _: RequestContext)).expects("uS", "lp", "bS", *).once()

    engineWith(ops, lp, disp, cert).advance("uS", "lp", "bS", trackable, Map(("lp", "bS") -> 0), ancestorsOf, Set("crsA", "crsB"), ctx)

    disp.enrolled shouldBe empty
  }

  "advance (Adaptive, no pre-assessment)" should "halt and open nothing (misconfigured)" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    // optionality not yet computed; Adaptive policy; no course is an assessment -> no pre-assessment -> halt.
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Adaptive", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Adaptive").anyNumberOfTimes()
    (lp.isAssessmentCourse(_: String, _: LpMeta)).expects(*, *).returns(false).anyNumberOfTimes()

    engineWith(ops, lp, disp, cert).advance("uC", "lp", "bC", trackable, Map(("lp", "bC") -> 0), ancestorsOf, Set.empty, ctx)

    disp.enrolled shouldBe empty // misconfigured Adaptive LP opens no course (no updateRecordV2 either)
  }

  "advance" should "count a waived course as complete in LP progress against the full denominator" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    // crsA waived (prior/tested-out), crsB not done -> done = 0 required + 1 waived = 1, total = 2
    // -> 50% / In-Progress. Old behavior (optional dropped from denominator) would have read 0/1 = 0%.
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(optionalRows("crsA")).anyNumberOfTimes()
    val updates = ListBuffer.empty[util.Map[String, AnyRef]]
    (ops.updateRecordV2(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: Boolean, _: RequestContext))
      .expects(*, *, *, *, *, *).returns(new Response()).anyNumberOfTimes()
    (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
      .expects(*, *, *, *, *, *, *).onCall { (_: String, _: String, _: util.Map[String, AnyRef], upd: util.Map[String, AnyRef],
        _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext) =>
        updates += upd; true }.anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Adaptive", "", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Adaptive").anyNumberOfTimes()

    engineWith(ops, lp, disp, cert).advance("uW", "lp", "bW", trackable, Map(("lp", "bW") -> 0), ancestorsOf, Set.empty, ctx)

    val root = updates.find(_.containsKey("completionpercentage")).get // the writeRootProgress update
    root.get("progress") shouldBe Integer.valueOf(1)
    root.get("completionpercentage") shouldBe Integer.valueOf(50)
    root.get("status") shouldBe Integer.valueOf(1)
  }

  "advance (LP with a competency framework)" should "credit the LP root once, as a root, when it completes" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    val competency = new RecordingCompetencyService(ops)
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "fw", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()
    stubUpdate(ops)
    (cert.publishSkillAwareCertificateIssueEvent(_: String, _: String, _: String, _: List[String], _: RequestContext))
      .expects("uE", "lp", "bE", List("a"), *).once()

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, competency)
      .advance("uE", "lp", "bE", List("crsA"), Map(("crsA", "bE:crsA") -> 2, ("lp", "bE") -> 0), ancestorsOf, Set.empty, ctx)

    competency.credited.toList shouldBe List(("fw", "lp", "bE", true))
  }

  it should "not credit the LP root again once it is already complete" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    val competency = new RecordingCompetencyService(ops)
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "fw", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()
    stubUpdate(ops)

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, competency)
      .advance("uF", "lp", "bF", List("crsA"), Map(("crsA", "bF:crsA") -> 2, ("lp", "bF") -> 2), ancestorsOf, Set.empty, ctx)

    competency.credited.filter(_._4) shouldBe empty
  }

  it should "not credit or certify when the completion write is not applied (another pod completed it)" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    val competency = new RecordingCompetencyService(ops)
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta("Strict", "fw", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()
    stubUpdate(ops, rootApplied = false)

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, competency)
      .advance("uG", "lp", "bG", List("crsA"), Map(("crsA", "bG:crsA") -> 2, ("lp", "bG") -> 0), ancestorsOf, Set.empty, ctx)

    competency.credited.filter(_._4) shouldBe empty
  }

  /** Adaptive waiver inputs: crsB teaches s1, which the learner's profile already holds. */
  private class AdaptiveCompetencyService(ops: CassandraOperation, assessed: Set[String]) extends CompetencyService(ops, "ks") {
    val assessedCalls: ListBuffer[(String, List[String])] = ListBuffer.empty
    override def onAssessed(userId: String, frameworkId: String, collectionId: String, batchId: String,
                            questionSetIds: List[String], ctx: RequestContext): Unit = ()
    override def meta(frameworkId: String, ctx: RequestContext): CompetencyMeta = CompetencyMeta.empty.copy(frameworkId = "fw", leaves = Set("s1"))
    override def claimsOf(nodeIds: List[String], m: CompetencyMeta, ctx: RequestContext): Map[String, List[String]] = Map("crsB" -> List("s1"))
    override def heldSkills(userId: String, ctx: RequestContext): Set[String] = Set("s1")
    override def assessedSkills(userId: String, batchId: String, questionSetIds: List[String], ctx: RequestContext): Set[String] = {
      assessedCalls += ((batchId, questionSetIds)); assessed
    }
  }

  private def adaptiveOptional(assessed: Set[String], policy: String = "Adaptive",
                               status: Map[(String, String), Int] = Map(("crsA", "bG:crsA") -> 2)): (Set[String], AdaptiveCompetencyService) = {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val competency = new AdaptiveCompetencyService(ops, assessed)
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    val optional = ListBuffer.empty[Set[String]]
    (ops.updateRecordV2(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: Boolean, _: RequestContext))
      .expects(*, *, *, *, *, *).onCall { (_: String, _: String, _: util.Map[String, AnyRef], upd: util.Map[String, AnyRef], _: Boolean, _: RequestContext) =>
        Option(upd.get("optional_nodes")).foreach(n => optional += n.asInstanceOf[util.Set[String]].asScala.toSet); new Response() }.anyNumberOfTimes()
    (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
      .expects(*, *, *, *, *, *, *).returns(true).anyNumberOfTimes()
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(LpMeta(policy, "fw", Map.empty[String, NodeMeta])).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns(policy).anyNumberOfTimes()
    (lp.isAssessmentCourse(_: String, _: LpMeta)).expects(*, *).onCall { (c: String, _: LpMeta) => c == "crsA" }.anyNumberOfTimes()
    (lp.questionSetsOf(_: String, _: LpMeta)).expects(*, *).returns(List("qs1")).anyNumberOfTimes()
    (lp.assessmentFlags(_: List[String], _: LpMeta)).expects(*, *).returns(Map("crsA" -> true, "crsB" -> false)).anyNumberOfTimes()

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, new FakeDispatcher, mock[CertificateUtil], competency)
      .advance("uG", "lp", "bG", trackable, Map(("lp", "bG") -> 0) ++ status, ancestorsOf, Set.empty, ctx)
    (optional.headOption.getOrElse(fail("optionality was not written")), competency)
  }

  "advance (Adaptive)" should "not waive on skills held from prior learning" in {
    val (optional, competency) = adaptiveOptional(assessed = Set.empty)
    optional shouldBe empty
    competency.assessedCalls.toList shouldBe List(("bG", List("qs1")))
  }

  it should "waive a course whose skills the pre-assessment proved" in {
    adaptiveOptional(assessed = Set("s1"))._1 shouldBe Set("crsB")
  }

  it should "not waive a course the learner completed before" in {
    adaptiveOptional(assessed = Set.empty, status = Map(("crsA", "bG:crsA") -> 2, ("crsB", "standalone") -> 2))._1 shouldBe empty
  }

  "advance (PriorLearning)" should "waive a course the learner completed in another batch" in {
    val (optional, competency) = adaptiveOptional(assessed = Set("s1"), policy = "PriorLearning", status = Map(("crsB", "standalone") -> 2))
    optional shouldBe Set("crsB")
    competency.assessedCalls shouldBe empty
  }

  it should "not waive on skills alone" in {
    adaptiveOptional(assessed = Set("s1"), policy = "PriorLearning", status = Map.empty)._1 shouldBe empty
  }

  /** Fails every skill credit, to show crediting can never block progression or the certificate. */
  private class FailingCompetencyService(ops: CassandraOperation) extends CompetencyService(ops, "ks") {
    override def onNodeCompleted(userId: String, frameworkId: String, nodeId: String, batchId: String,
                                 isRoot: Boolean, completedOn: Long, ctx: RequestContext): Unit =
      throw new RuntimeException("ledger down")
  }

  private def strictMeta(lp: LpPolicyUtil, meta: LpMeta): Unit = {
    (lp.lpMeta(_: String, _: RequestContext)).expects(*, *).returns(meta).anyNumberOfTimes()
    (lp.policyOf(_: LpMeta)).expects(*).returns("Strict").anyNumberOfTimes()
    (lp.isAssessmentCourse(_: String, _: LpMeta)).expects(*, *).returns(false).anyNumberOfTimes()
  }

  "advance (not enrolled in the LP batch)" should "do nothing" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]

    engineWith(ops, lp, disp, cert).advance("uX", "lp", "bX", trackable, Map(("crsA", "bX:crsA") -> 2), ancestorsOf, Set("crsA"), ctx)

    disp.enrolled shouldBe empty
  }

  "advance (LP metadata unavailable)" should "not save optionality and open nothing" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    strictMeta(lp, LpMeta("Strict", "", Map.empty[String, NodeMeta], loaded = false))
    (ops.updateRecordV2(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: Boolean, _: RequestContext))
      .expects(*, *, *, *, *, *).never()

    engineWith(ops, lp, disp, cert).advance("uM", "lp", "bM", trackable, Map(("lp", "bM") -> 0), ancestorsOf, Set.empty, ctx)

    disp.enrolled shouldBe empty
  }

  "advance (skill crediting fails)" should "still open the next level" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    strictMeta(lp, LpMeta("Strict", "fw", Map.empty[String, NodeMeta]))
    stubUpdate(ops)

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, new FailingCompetencyService(ops))
      .advance("uH", "lp", "bH", trackable, Map(("lp", "bH") -> 0, ("crsA", "bH:crsA") -> 2), ancestorsOf, Set("crsA"), ctx)

    disp.enrolled.toList shouldBe List(("uH", "crsB", "bH:crsB"))
  }

  it should "still issue the certificate when the LP completes" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    strictMeta(lp, LpMeta("Strict", "fw", Map.empty[String, NodeMeta]))
    stubUpdate(ops)
    (cert.publishCertificateIssueEvent(_: String, _: String, _: String, _: RequestContext)).expects("uK", "lp", "bK", *).once()

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, new FailingCompetencyService(ops))
      .advance("uK", "lp", "bK", List("crsA"), Map(("lp", "bK") -> 0, ("crsA", "bK:crsA") -> 2), ancestorsOf, Set.empty, ctx)
  }

  "advance (completed nodes)" should "credit only the LP's courses, never its units or levels" in {
    val ops = mock[CassandraOperation]
    val lp = mock[LpPolicyUtil]
    val disp = new FakeDispatcher
    val cert = mock[CertificateUtil]
    val competency = new RecordingCompetencyService(ops)
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows).anyNumberOfTimes()
    strictMeta(lp, LpMeta("Strict", "fw", Map.empty[String, NodeMeta]))
    (lp.questionSetsOf(_: String, _: LpMeta)).expects(*, *).returns(Nil).anyNumberOfTimes()
    stubUpdate(ops)

    new LpProgressionEngine(ops, "ks", "user_enrolments", lp, disp, cert, competency)
      .advance("uN", "lp", "bN", trackable, Map(("lp", "bN") -> 0, ("crsA", "bN:crsA") -> 2), ancestorsOf, Set("crsA", "L1", "unit-1"), ctx)

    competency.credited.toList shouldBe List(("fw", "crsA", "bN:crsA", false))
  }
}
