package org.sunbird.viewer.actor

import java.util
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.{ActorSystem, Props}
import org.apache.pekko.testkit.TestKit
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.request.{Request, RequestContext}
import org.sunbird.response.Response
import org.sunbird.viewer.competency._

import scala.collection.JavaConverters._
import scala.concurrent.duration.FiniteDuration

// The evidence a learner's profile shows, through CompetencyActor over a stubbed CompetencyService.
class ProfileEvidenceActorTest extends AnyFlatSpec with Matchers with MockFactory {

  val system: ActorSystem = ActorSystem.create("profile-evidence-actor-test")

  private val live = Evidence("u1", "a", "e1", "fw", SourceType.EXTERNAL, "cert-1", "", None, None, Some("issuer"), 1000L)
  private val revoked = live.copy(evidenceId = "e2", revoked = true, revokedReason = Some("wrong mapping"))

  private class StubService(ops: CassandraOperation) extends CompetencyService(ops, "sunbird_courses") {
    override def profileWithEvidence(userId: String, ctx: RequestContext): List[(SkillEntry, List[Evidence])] =
      List(SkillEntry("a", "fw", SourceType.EXTERNAL, "e1", 1000L) -> List(revoked, live))
  }

  private def evidence(): List[util.Map[String, AnyRef]] = {
    val r = new Request; r.setOperation("profileRead"); r.setRequestContext(new RequestContext())
    r.put("userId", "u1"); r.put("evidence", "true")
    val probe = new TestKit(system)
    system.actorOf(Props(new CompetencyActor().configure(mock[CassandraOperation], new StubService(mock[CassandraOperation]))))
      .tell(r, probe.testActor)
    val skills = probe.receiveOne(FiniteDuration.apply(15, TimeUnit.SECONDS)).asInstanceOf[Response].getResult
      .get("skills").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    skills.get(0).get("evidence").asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala.toList
  }

  "profileRead" should "show why a revoked row was revoked" in {
    val rows = evidence()
    rows.head.get("revoked") shouldBe java.lang.Boolean.TRUE
    rows.head.get("revokedReason") shouldBe "wrong mapping"
  }

  it should "leave revokedReason out of a live row" in {
    evidence()(1).containsKey("revokedReason") shouldBe false
  }

  it should "never show a note" in {
    evidence().foreach(_.containsKey("note") shouldBe false)
  }
}
