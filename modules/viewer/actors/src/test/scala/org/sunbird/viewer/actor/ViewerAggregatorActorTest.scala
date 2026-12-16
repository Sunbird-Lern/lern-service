package org.sunbird.viewer.actor

import java.util
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.{ActorSystem, Props}
import org.apache.pekko.testkit.TestKit
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.activity.util.HierarchyRelationsUtil
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.common.PropertiesCache
import org.sunbird.request.{Request, RequestContext}
import org.sunbird.response.Response

import scala.concurrent.duration.FiniteDuration

/**
 * Unit tests for ViewerAggregatorActor guard branches (deterministic, no hierarchy fixture needed):
 *  - missing userId/courseId -> skip, still replies success.
 *  - no consumption rows -> early return, NO aggregate/enrolment writes.
 * The full recursive-rollup happy path depends on a published hierarchy_relations fixture and is
 * better exercised as an integration test; these guards pin the cheap-exit correctness.
 */
class ViewerAggregatorActorTest extends AnyFlatSpec with Matchers with MockFactory {

  val system: ActorSystem = ActorSystem.create("viewer-aggregator-test")

  private def emptyRows: Response = {
    val r = new Response(); r.put("response", new util.ArrayList[util.Map[String, AnyRef]]()); r
  }

  private def callActor(request: Request, props: Props): Response = {
    val probe = new TestKit(system)
    val actorRef = system.actorOf(props)
    actorRef.tell(request, probe.testActor)
    probe.expectMsgType[Response](FiniteDuration.apply(15, TimeUnit.SECONDS))
  }

  private def aggRequest(userId: String, courseId: String): Request = {
    val req = new Request
    req.setOperation("aggregate")
    if (userId != null) req.put("userId", userId)
    if (courseId != null) req.put("courseId", courseId)
    req.put("batchId", "b1")
    req
  }

  "aggregate" should "skip and reply success when userId/courseId are missing" in {
    val ops = mock[CassandraOperation]
    val hru = mock[HierarchyRelationsUtil]
    // no cassandra / hierarchy interaction expected on the missing-id guard
    val result = callActor(aggRequest(null, null), Props(new ViewerAggregatorActor().configure(ops, hru)))
    result should not be null
  }

  "aggregate" should "early-return with no writes when there is no consumption" in {
    val ops = mock[CassandraOperation]
    val hru = mock[HierarchyRelationsUtil]
    // not an LP (empty trackablenodes) -> the LP bootstrap branch is skipped
    (hru.getTrackableNodes(_: String, _: RequestContext)).expects(*, *).returns(Nil)
    // readConsumption -> empty; must NOT reach batchUpdateWithPutAll / updateRecordV2
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(*, *, *, *, *).returns(emptyRows)
    val result = callActor(aggRequest("u1", "c1"), Props(new ViewerAggregatorActor().configure(ops, hru)))
    result should not be null
  }

  // contentstatus is appended to (map + {delta}), so only leaves that are new or moved up are written
  "contentStatusDelta" should "keep new and higher leaves only" in {
    val existing = new util.HashMap[String, AnyRef]() {{
      put("leaf-a", Integer.valueOf(2))
      put("leaf-b", Integer.valueOf(1))
      put("leaf-d", Integer.valueOf(2))
    }}
    val fresh = Map[String, AnyRef]("leaf-a" -> Integer.valueOf(2), "leaf-b" -> Integer.valueOf(2),
      "leaf-c" -> Integer.valueOf(1), "leaf-d" -> Integer.valueOf(1))
    val delta = ViewerAggregatorActor.contentStatusDelta(existing, fresh)
    delta.get("leaf-b") shouldBe Integer.valueOf(2)
    delta.get("leaf-c") shouldBe Integer.valueOf(1)
    delta.size() shouldBe 2
  }

  it should "tolerate a null existing map" in {
    val delta = ViewerAggregatorActor.contentStatusDelta(null, Map[String, AnyRef]("leaf-a" -> Integer.valueOf(1)))
    delta.get("leaf-a") shouldBe Integer.valueOf(1)
    delta.size() shouldBe 1
  }

  // --- Phase 2: NoContext rollup fans out from the collapsed trigger key to the user's real enrolments ---

  private def withMode[T](mode: String, scope: String)(body: => T): T = {
    val cache = PropertiesCache.getInstance()
    cache.saveConfigProperty("viewer_context_mode", mode)
    cache.saveConfigProperty("viewer_carry_scope", scope)
    try body finally {
      cache.saveConfigProperty("viewer_context_mode", "strict")
      cache.saveConfigProperty("viewer_carry_scope", "content")
    }
  }

  private def rowsOf(rows: util.Map[String, AnyRef]*): Response = {
    val r = new Response(); val l = new util.ArrayList[util.Map[String, AnyRef]](); rows.foreach(l.add); r.put("response", l); r
  }
  private def enrol(course: String, batch: String, status: Int): util.Map[String, AnyRef] = new util.HashMap[String, AnyRef]() {{
    put("courseId", course); put("batchId", batch); put("active", java.lang.Boolean.TRUE); put("status", Integer.valueOf(status))
  }}
  private def uccLeaf(leaf: String, status: Int): util.Map[String, AnyRef] = new util.HashMap[String, AnyRef]() {{
    put("contentid", leaf); put("status", Integer.valueOf(status))
  }}

  "aggregate in noContext content mode" should "fan out to the enrolment containing the leaf and update progress WITHOUT storing contentstatus" in {
    withMode("noContext", "content") {
      val ops = mock[CassandraOperation]
      val hru = mock[HierarchyRelationsUtil]
      // course c1 has leaves leaf1, leaf2; leaf1 sits directly under c1
      (hru.getLeafNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(List("leaf1", "leaf2")).anyNumberOfTimes()
      (hru.getAncestors(_: String, _: String, _: RequestContext)).expects("c1", "leaf1", *).returning(List("c1")).anyNumberOfTimes()
      (hru.getOptionalNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(List()).anyNumberOfTimes()
      (hru.getTrackableNodes(_: String, _: RequestContext)).expects(*, *).returning(Nil).anyNumberOfTimes()
      // enrolments: {userid} only -> one active top-level enrolment (c1, b1); {userid,courseid,batchid} -> optional_nodes read
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) =>
          f.containsKey("userid") && !f.containsKey("courseid") && !f.containsKey("collectionid") })
        .returning(rowsOf(enrol("c1", "b1", 1))).anyNumberOfTimes()
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => f.containsKey("courseid") })
        .returning(rowsOf(enrol("c1", "b1", 1))).anyNumberOfTimes()
      // leaf reads at (leaf,leaf,leaf): leaf1 done, leaf2 absent
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => f.get("contentid") == "leaf1" })
        .returning(rowsOf(uccLeaf("leaf1", 2))).anyNumberOfTimes()
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => f.get("contentid") == "leaf2" })
        .returning(emptyRows).anyNumberOfTimes()
      (ops.batchUpdateWithPutAll(_: String, _: String, _: util.List[util.Map[String, util.Map[String, AnyRef]]], _: RequestContext))
        .expects(*, *, *, *).returning(new Response()).anyNumberOfTimes()
      // ASSERTION: enrolment (c1,b1) -> progress=1, status=1 (leaf1 done of 2), and NO contentstatus column (content = resolve-on-read)
      (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
        .expects(where { (_: String, _: String, sel: util.Map[String, AnyRef], upd: util.Map[String, AnyRef], app: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext) =>
          sel.get("courseid") == "c1" && sel.get("batchid") == "b1" &&
          upd.get("progress") == Integer.valueOf(1) && upd.get("status") == Integer.valueOf(1) && app.isEmpty })
        .returning(true).once()
      val req = new Request; req.setOperation("aggregate")
      req.put("userId", "u1"); req.put("courseId", "leaf1"); req.put("batchId", "leaf1"); req.put("contentId", "leaf1")
      val result = callActor(req, Props(new ViewerAggregatorActor().configure(ops, hru)))
      result should not be null
    }
  }

  "aggregate in noContext collection mode" should "fan out to every active batch of the collection and DO store contentstatus" in {
    withMode("noContext", "collection") {
      val ops = mock[CassandraOperation]
      val hru = mock[HierarchyRelationsUtil]
      (hru.getLeafNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(List("leaf1", "leaf2")).anyNumberOfTimes()
      (hru.getAncestors(_: String, _: String, _: RequestContext)).expects("c1", *, *).returning(List("c1")).anyNumberOfTimes()
      (hru.getOptionalNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(List()).anyNumberOfTimes()
      (hru.getTrackableNodes(_: String, _: RequestContext)).expects(*, *).returning(Nil).anyNumberOfTimes()
      // enrolments {userid} -> two active batches b1, b2 of c1
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) =>
          f.containsKey("userid") && !f.containsKey("courseid") && !f.containsKey("collectionid") })
        .returning(rowsOf(enrol("c1", "b1", 1), enrol("c1", "b2", 1))).anyNumberOfTimes()
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => f.containsKey("courseid") })
        .returning(rowsOf(enrol("c1", "b1", 1))).anyNumberOfTimes()
      // (collection, collection) slice -> leaf1 done
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) =>
          f.containsKey("collectionid") && f.get("collectionid") == "c1" && !f.containsKey("contentid") })
        .returning(rowsOf(uccLeaf("leaf1", 2))).anyNumberOfTimes()
      (ops.batchUpdateWithPutAll(_: String, _: String, _: util.List[util.Map[String, util.Map[String, AnyRef]]], _: RequestContext))
        .expects(*, *, *, *).returning(new Response()).anyNumberOfTimes()
      // both batches get updated, each WITH a contentstatus map (collection = materialized)
      (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
        .expects(where { (_: String, _: String, sel: util.Map[String, AnyRef], upd: util.Map[String, AnyRef], app: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext) =>
          sel.get("batchid") == "b1" && app.containsKey("contentstatus") && upd.get("progress") == Integer.valueOf(1) })
        .returning(true).once()
      (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
        .expects(where { (_: String, _: String, sel: util.Map[String, AnyRef], upd: util.Map[String, AnyRef], app: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext) =>
          sel.get("batchid") == "b2" && app.containsKey("contentstatus") && upd.get("progress") == Integer.valueOf(1) })
        .returning(true).once()
      val req = new Request; req.setOperation("aggregate")
      req.put("userId", "u1"); req.put("courseId", "c1"); req.put("batchId", "c1"); req.put("contentId", "leaf1")
      val result = callActor(req, Props(new ViewerAggregatorActor().configure(ops, hru)))
      result should not be null
    }
  }

  "aggregate in noContext mode" should "skip the recompute (no writes) when the target enrolment is already complete" in {
    withMode("noContext", "content") {
      val ops = mock[CassandraOperation]
      val hru = mock[HierarchyRelationsUtil]
      (hru.getLeafNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(List("leaf1", "leaf2")).anyNumberOfTimes()
      // one active enrolment, already status=2
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) =>
          f.containsKey("userid") && !f.containsKey("courseid") && !f.containsKey("collectionid") })
        .returning(rowsOf(enrol("c1", "b1", 2))).anyNumberOfTimes()
      // NO updateRecordIf / batchUpdateWithPutAll / leaf-read expectations -> any such call fails the strict mock (proves the guard skipped)
      val req = new Request; req.setOperation("aggregate")
      req.put("userId", "u1"); req.put("courseId", "leaf1"); req.put("batchId", "leaf1"); req.put("contentId", "leaf1")
      val result = callActor(req, Props(new ViewerAggregatorActor().configure(ops, hru)))
      result should not be null
    }
  }

  // --- strict rollup enrolment writes: append-only contentstatus, unchanged rows skipped, completed rows guarded ---

  private def strictEnrol(status: Int, progress: Int, pct: Int, contentStatus: (String, Int)*): util.Map[String, AnyRef] = {
    val row = enrol("c1", "b1", status)
    row.put("progress", Integer.valueOf(progress)); row.put("completionPercentage", Integer.valueOf(pct))
    val cs = new util.HashMap[String, AnyRef](); contentStatus.foreach { case (k, v) => cs.put(k, Integer.valueOf(v)) }
    row.put("contentStatus", cs); row
  }

  private def strictRollup(enrolRow: util.Map[String, AnyRef], consumed: (String, Int)*)(expectWrites: CassandraOperation => Unit): Unit =
    strictRollupWith(Nil, enrolRow, consumed: _*)(expectWrites)

  private def strictRollupWith(optional: List[String], enrolRow: util.Map[String, AnyRef], consumed: (String, Int)*)
                              (expectWrites: CassandraOperation => Unit): Unit =
    withMode("strict", "content") {
      val ops = mock[CassandraOperation]
      val hru = mock[HierarchyRelationsUtil]
      (hru.getLeafNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(List("leaf1", "leaf2")).anyNumberOfTimes()
      (hru.getAncestors(_: String, _: String, _: RequestContext)).expects("c1", *, *).returning(List("c1")).anyNumberOfTimes()
      (hru.getOptionalNodes(_: String, _: String, _: RequestContext)).expects("c1", "c1", *).returning(optional).anyNumberOfTimes()
      (hru.getTrackableNodes(_: String, _: RequestContext)).expects(*, *).returning(Nil).anyNumberOfTimes()
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => f.containsKey("collectionid") })
        .returning(rowsOf(consumed.map { case (l, st) => uccLeaf(l, st) }: _*)).anyNumberOfTimes()
      (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
        .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) =>
          f.containsKey("userid") && !f.containsKey("collectionid") })
        .returning(rowsOf(enrolRow)).once()
      (ops.batchUpdateWithPutAll(_: String, _: String, _: util.List[util.Map[String, util.Map[String, AnyRef]]], _: RequestContext))
        .expects(*, *, *, *).returning(new Response()).anyNumberOfTimes()
      expectWrites(ops)
      callActor(aggRequest("u1", "c1"), Props(new ViewerAggregatorActor().configure(ops, hru))) should not be null
    }

  "aggregate (strict)" should "read the enrolments once and append only the new leaf, guarded on status != 2" in {
    strictRollup(strictEnrol(1, 1, 50, "leaf1" -> 2), "leaf1" -> 2, "leaf2" -> 1) { ops =>
      (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
        .expects(where { (_: String, _: String, _: util.Map[String, AnyRef], upd: util.Map[String, AnyRef],
          app: util.Map[String, util.Map[String, AnyRef]], cond: util.Map[String, AnyRef], _: RequestContext) =>
          upd.isEmpty && app.get("contentstatus") == java.util.Collections.singletonMap("leaf2", Integer.valueOf(1)) &&
          cond.get("status") == Integer.valueOf(2) })
        .returning(true).once()
    }
  }

  it should "not write an enrolment row when nothing changed" in {
    // no updateRecordIf expectation -> a write fails the strict mock
    strictRollup(strictEnrol(1, 1, 50, "leaf1" -> 2, "leaf2" -> 1), "leaf1" -> 2, "leaf2" -> 1) { _ => }
  }

  it should "never rewrite a completed enrolment (e.g. content added by a republish)" in {
    strictRollup(strictEnrol(2, 2, 100, "leaf1" -> 2), "leaf1" -> 2) { _ => }
  }

  it should "record a completed optional leaf in contentStatus while progress counts only required leaves" in {
    strictRollupWith(List("leaf2"), strictEnrol(0, 0, 0), "leaf2" -> 2) { ops =>
      (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
        .expects(where { (_: String, _: String, _: util.Map[String, AnyRef], upd: util.Map[String, AnyRef],
          app: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext) =>
          upd.isEmpty && app.get("contentstatus") == java.util.Collections.singletonMap("leaf2", Integer.valueOf(2)) })
        .returning(true).once()
    }
  }

  "aggregate on a Learning Path root" should "write nothing when the learner has no root enrolment" in {
    val ops = mock[CassandraOperation]
    val hru = mock[HierarchyRelationsUtil]
    (hru.getLeafNodes(_: String, _: String, _: RequestContext)).expects(*, *, *).returning(List("leaf1")).anyNumberOfTimes()
    (hru.getAncestors(_: String, _: String, _: RequestContext)).expects(*, *, *).returning(List("crsA", "lp")).anyNumberOfTimes()
    (hru.getOptionalNodes(_: String, _: String, _: RequestContext)).expects(*, *, *).returning(Nil).anyNumberOfTimes()
    (hru.getTrackableNodes(_: String, _: RequestContext)).expects(*, *).returning(List("crsA")).anyNumberOfTimes()
    // consumption exists at the LP root; the only enrolment is a leftover child row, no root row
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => f.containsKey("collectionid") })
      .returning(rowsOf(uccLeaf("leaf1", 2))).anyNumberOfTimes()
    (ops.getRecords(_: String, _: String, _: util.Map[String, AnyRef], _: util.List[String], _: RequestContext))
      .expects(where { (_: String, _: String, f: util.Map[String, AnyRef], _: util.List[String], _: RequestContext) => !f.containsKey("collectionid") })
      .returning(rowsOf(enrol("crsA", "b1:crsA", 1))).anyNumberOfTimes()
    (ops.batchUpdateWithPutAll(_: String, _: String, _: util.List[util.Map[String, util.Map[String, AnyRef]]], _: RequestContext))
      .expects(*, *, *, *).never()
    (ops.updateRecordIf(_: String, _: String, _: util.Map[String, AnyRef], _: util.Map[String, AnyRef], _: util.Map[String, util.Map[String, AnyRef]], _: util.Map[String, AnyRef], _: RequestContext))
      .expects(*, *, *, *, *, *, *).never()

    callActor(aggRequest("u1", "lp"), Props(new ViewerAggregatorActor().configure(ops, hru))) should not be null
  }
}
