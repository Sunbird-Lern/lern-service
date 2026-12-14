package org.sunbird.viewer.actor

import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.viewer.competency._

import scala.collection.JavaConverters._

class CompetencyResponsesSpec extends AnyFlatSpec with Matchers {

  private def keys(m: util.Map[String, AnyRef]): Set[String] = m.keySet.asScala.toSet

  private def list(v: AnyRef): List[AnyRef] = v.asInstanceOf[util.List[AnyRef]].asScala.toList

  private val entry = SkillEntry("a", "fw", SourceType.COURSE, "e1", 1000L)
  private val ev = Evidence("u1", "a", "e1", "fw", SourceType.ASSESSMENT, "q1", "b1",
    Some(8.0), None, Some("iss"), 2000L)

  "skillEntry" should "leave evidence out unless it is given" in {
    val m = CompetencyResponses.skillEntry(entry, None)
    keys(m) shouldBe Set("skillId", "frameworkId", "sourceType", "attainedOn")
    m.get("attainedOn") shouldBe new util.Date(1000L)
    list(CompetencyResponses.skillEntry(entry, Some(List(ev))).get("evidence")) should have size 1
  }

  "evidence" should "include optional values only when defined" in {
    val m = CompetencyResponses.evidence(ev)
    keys(m) shouldBe Set("evidenceId", "sourceType", "sourceId", "score", "issuerId", "occurredOn", "revoked")
    m.get("score") shouldBe java.lang.Double.valueOf(8.0)
    m.get("revoked") shouldBe java.lang.Boolean.FALSE
    m.get("occurredOn") shouldBe new util.Date(2000L)
  }

  it should "give the reason a row was revoked" in {
    CompetencyResponses.evidence(ev.copy(revoked = true, revokedReason = Some("wrong"))).get("revokedReason") shouldBe "wrong"
  }

  "roleGap" should "measure a resolved role" in {
    val m = CompetencyResponses.roleGap("fw", "r1",
      Some((List(GapRow("a", GapCalculator.MET), GapRow("b", GapCalculator.MISSING)), 50)))
    m.get("role") shouldBe "r1"
    m.get("frameworkId") shouldBe "fw"
    m.get("resolved") shouldBe java.lang.Boolean.TRUE
    m.get("readiness") shouldBe Integer.valueOf(50)
    m.get("required") shouldBe Integer.valueOf(2)
    m.get("met") shouldBe Integer.valueOf(1)
    list(m.get("gap")) should have size 2
    list(m.get("outstanding")) shouldBe List("b")
  }

  it should "give an unresolved role no readiness" in {
    val m = CompetencyResponses.roleGap("fw", "r1", None)
    m.get("resolved") shouldBe java.lang.Boolean.FALSE
    m.containsKey("readiness") shouldBe true
    m.get("readiness") shouldBe (null: AnyRef)
    m.get("required") shouldBe Integer.valueOf(0)
    m.get("met") shouldBe Integer.valueOf(0)
    list(m.get("gap")) shouldBe Nil
    list(m.get("outstanding")) shouldBe Nil
  }

  "candidate" should "list the candidate's skills sorted" in {
    val m = CompetencyResponses.candidate(RankedCandidate(Candidate("c1", "Course", "Course", Set("b", "a")), 2, 1, 3))
    keys(m) shouldBe Set("identifier", "name", "primaryCategory", "skills", "gapCovered", "alreadyHeld", "totalSkills")
    list(m.get("skills")) shouldBe List("a", "b")
    m.get("gapCovered") shouldBe Integer.valueOf(2)
  }

  "coverageRow" should "carry who teaches the skill" in {
    val m = CompetencyResponses.coverageRow(CoverageRow("a", List("k1"), GapCalculator.COVERED))
    keys(m) shouldBe Set("skillId", "status", "taughtBy")
    list(m.get("taughtBy")) shouldBe List("k1")
  }

  "diffRow" should "add retired only when the role was retired" in {
    val plain = CompetencyResponses.diffRow(RoleDiff("r1", Set("b", "a"), Set.empty, Set.empty, Set.empty))
    plain.containsKey("retired") shouldBe false
    list(plain.get("added")) shouldBe List("a", "b")
    plain.get("changed") shouldBe java.lang.Boolean.TRUE
    CompetencyResponses.diffRow(RoleDiff("r1", Set.empty, Set.empty, Set.empty, Set.empty, retired = true))
      .get("retired") shouldBe java.lang.Boolean.TRUE
    plain.containsKey("reactivated") shouldBe false
    CompetencyResponses.diffRow(RoleDiff("r1", Set.empty, Set.empty, Set("a"), Set.empty, reactivated = true))
      .get("reactivated") shouldBe java.lang.Boolean.TRUE
  }

  "roleRow" should "give updatedOn only once it is set" in {
    CompetencyResponses.roleRow(RoleDefinition("r1", "R", Set("a"))).get("updatedOn") shouldBe (null: AnyRef)
    CompetencyResponses.roleRow(RoleDefinition("r1", "R", Set("a"), updatedOn = 5L)).get("updatedOn") shouldBe new util.Date(5L)
  }

  "assignmentRow" should "give null for an absent role or caller" in {
    val m = CompetencyResponses.assignmentRow(RoleAssignmentChange("u1", "c1", "fw", None, Set("b", "a"), "SELF", None, 9L))
    keys(m) should contain allOf("assignedRole", "changedBy", "changedOn")
    m.get("assignedRole") shouldBe (null: AnyRef)
    m.get("changedBy") shouldBe (null: AnyRef)
    list(m.get("targetRoles")) shouldBe List("a", "b")
    m.get("changedOn") shouldBe new util.Date(9L)
  }
}
