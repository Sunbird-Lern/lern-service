package org.sunbird.viewer.actor

import java.util
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.{ActorSystem, Props}
import org.apache.pekko.testkit.TestKit
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.exception.ProjectCommonException
import org.sunbird.request.{Request, RequestContext}
import org.sunbird.response.Response
import org.sunbird.viewer.competency._

import scala.collection.JavaConverters._
import scala.concurrent.duration.FiniteDuration

// One current role plus target roles from any framework, through CompetencyActor over a stubbed CompetencyService.
class CrossFrameworkRolesActorTest extends AnyFlatSpec with Matchers with MockFactory {

  val system: ActorSystem = ActorSystem.create("cross-framework-roles-test")

  private val frontend = "frontend_skills_v2"
  private val backend = "backend_skills"

  private class StubService(ops: CassandraOperation, rows: List[RoleAssignment]) extends CompetencyService(ops, "sunbird_courses") {
    var updated: Option[RoleAssignment] = None
    var recommendedFor: Option[(String, String)] = None
    override def roles(userId: String, ctx: RequestContext): List[RoleAssignment] = rows
    override def updateRole(a: RoleAssignment, ctx: RequestContext, changedBy: Option[String]): Unit = updated = Some(a)
    override def gap(userId: String, frameworkId: String, roleId: String,
                     ctx: RequestContext): Option[(List[GapRow], Int)] = Some((Nil, 100))
    override def recommend(userId: String, frameworkId: String, roleId: String,
                           ctx: RequestContext): (List[String], List[RankedCandidate]) = {
      recommendedFor = Some(frameworkId -> roleId); (Nil, Nil)
    }
  }

  private def row(fw: String, current: Option[String], targets: String*) =
    RoleAssignment("u1", fw, current, targets.toSet, if (current.isDefined) RoleSource.HRMS else RoleSource.SELF, 0L)

  private val asha = List(row(frontend, Some("junior-frontend"), "async-dev"), row(backend, None, "api-developer"))

  private def send(req: Request, svc: StubService): AnyRef = {
    val ops = mock[CassandraOperation]
    val probe = new TestKit(system)
    system.actorOf(Props(new CompetencyActor().configure(ops, svc))).tell(req, probe.testActor)
    probe.receiveOne(FiniteDuration.apply(15, TimeUnit.SECONDS))
  }

  private def request(op: String, params: (String, AnyRef)*): Request = {
    val r = new Request; r.setOperation(op); r.setRequestContext(new RequestContext())
    r.put("userId", "u1")
    params.foreach { case (k, v) => r.put(k, v) }
    r
  }

  private def stub(rows: List[RoleAssignment]) = new StubService(mock[CassandraOperation], rows)

  private def result(x: AnyRef): util.Map[String, AnyRef] = x.asInstanceOf[Response].getResult

  "roleUpdate" should "set targets in the requested framework only" in {
    val svc = stub(asha)
    send(request("roleUpdate", "frameworkId" -> backend, "targetRoles" -> util.Arrays.asList("api-developer", "devops")), svc)
    svc.updated.map(a => (a.frameworkId, a.currentRole, a.targetRoles)) shouldBe
      Some((backend, None, Set("api-developer", "devops")))
  }

  it should "default to the current role's framework when frameworkId is missing" in {
    val svc = stub(asha)
    send(request("roleUpdate", "targetRoles" -> util.Arrays.asList("lead-frontend")), svc)
    svc.updated.map(_.frameworkId) shouldBe Some(frontend)
  }

  it should "default to the learner's only framework when there is no current role" in {
    val svc = stub(List(row(backend, None, "api-developer")))
    send(request("roleUpdate", "targetRoles" -> util.Arrays.asList("devops")), svc)
    svc.updated.map(_.frameworkId) shouldBe Some(backend)
  }

  it should "require frameworkId when the learner has several frameworks and no current role" in {
    val svc = stub(List(row(frontend, None, "async-dev"), row(backend, None, "api-developer")))
    send(request("roleUpdate", "targetRoles" -> util.Arrays.asList("devops")), svc)
      .asInstanceOf[ProjectCommonException].getErrorResponseCode shouldBe 400
    svc.updated shouldBe None
  }

  it should "keep the framework's existing targets when targetRoles is absent" in {
    val svc = stub(asha)
    send(request("roleUpdate", "frameworkId" -> backend), svc)
    svc.updated.map(_.targetRoles) shouldBe Some(Set("api-developer"))
  }

  "gapRead" should "return the current role and every target, each with its framework" in {
    val res = result(send(request("gapRead"), stub(asha)))
    res.get("frameworkId") shouldBe frontend
    val current = res.get("current").asInstanceOf[util.Map[String, AnyRef]]
    (current.get("role"), current.get("frameworkId")) shouldBe ("junior-frontend", frontend)
    res.get("targets").asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala
      .map(t => t.get("frameworkId") -> t.get("role")).toList shouldBe List(backend -> "api-developer", frontend -> "async-dev")
  }

  it should "measure only the requested framework" in {
    val res = result(send(request("gapRead", "frameworkId" -> backend), stub(asha)))
    res.get("frameworkId") shouldBe backend
    res.get("current") shouldBe (null: AnyRef)
    res.get("targets").asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala.map(_.get("role")).toList shouldBe
      List("api-developer")
  }

  "recommend" should "prefer a target in the current role's framework" in {
    val svc = stub(asha)
    send(request("recommend"), svc)
    svc.recommendedFor shouldBe Some(frontend -> "async-dev")
  }

  it should "use a target from another framework when the current role's framework has none" in {
    val svc = stub(List(row(frontend, Some("junior-frontend")), row(backend, None, "api-developer")))
    send(request("recommend"), svc)
    svc.recommendedFor shouldBe Some(backend -> "api-developer")
  }
}
