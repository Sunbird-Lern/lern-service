package org.sunbird.viewer.engine

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.activity.util.HierarchyRelationsUtil
import org.sunbird.request.RequestContext

// An LP opens a course by enrolling the learner into its course batch; content in a course not opened yet is locked.
class LpCourseGateSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val ctx = new RequestContext()

  // lp -> level L1 -> crsA -> unit-1 -> leafA ; lp -> L1 -> qsL (directly under the level)
  private def relations(trackable: List[String]): HierarchyRelationsUtil = {
    val hru = mock[HierarchyRelationsUtil]
    (hru.getTrackableNodes(_: String, _: RequestContext)).expects("lp", *).returning(trackable).anyNumberOfTimes()
    (hru.getAncestors(_: String, _: String, _: RequestContext)).expects("lp", "leafA", *)
      .returning(List("unit-1", "crsA", "L1", "lp")).anyNumberOfTimes()
    (hru.getAncestors(_: String, _: String, _: RequestContext)).expects("lp", "qsL", *)
      .returning(List("L1", "lp")).anyNumberOfTimes()
    hru
  }

  private def gate(trackable: List[String], enrolledIn: Set[(String, String)], batches: Set[(String, String)]) =
    new LpCourseGate(relations(trackable),
      (_, course, batch, _) => enrolledIn((course, batch)),
      (course, batch, _) => batches((course, batch)))

  "lockedCourse" should "lock content in a course the learner is not enrolled into" in {
    gate(List("crsA"), Set.empty, Set(("crsA", "b1:crsA"))).lockedCourse("u1", "lp", "b1", "leafA", ctx) shouldBe Some("crsA")
  }

  it should "allow content in a course the path has opened" in {
    gate(List("crsA"), Set(("crsA", "b1:crsA")), Set(("crsA", "b1:crsA"))).lockedCourse("u1", "lp", "b1", "leafA", ctx) shouldBe None
  }

  it should "allow content that sits outside every LP course" in {
    gate(List("crsA"), Set.empty, Set(("crsA", "b1:crsA"))).lockedCourse("u1", "lp", "b1", "qsL", ctx) shouldBe None
  }

  it should "allow a collection that is not a Learning Path" in {
    gate(Nil, Set.empty, Set.empty).lockedCourse("u1", "lp", "b1", "leafA", ctx) shouldBe None
  }

  it should "not lock learners out of an LP batch created without its course batches" in {
    gate(List("crsA"), Set.empty, Set.empty).lockedCourse("u1", "lp", "b1", "leafA", ctx) shouldBe None
  }

  it should "allow when an identifier is missing" in {
    gate(List("crsA"), Set.empty, Set(("crsA", "b1:crsA"))).lockedCourse("u1", "lp", "", "leafA", ctx) shouldBe None
  }
}
