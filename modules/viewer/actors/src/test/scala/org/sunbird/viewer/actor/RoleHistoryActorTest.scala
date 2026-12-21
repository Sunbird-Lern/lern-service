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

import scala.concurrent.duration.FiniteDuration

// Role history and updatedOn through CompetencyActor, over a stubbed CompetencyService.
class RoleHistoryActorTest extends AnyFlatSpec with Matchers with MockFactory {

  val system: ActorSystem = ActorSystem.create("role-history-actor-test")

  private class StubService(ops: CassandraOperation) extends CompetencyService(ops, "sunbird_courses") {
    var askedFor: Option[String] = None
    var assignedBy: Option[String] = None
    override def roleAssignmentHistory(userId: String, ctx: RequestContext): List[RoleAssignmentChange] = {
      askedFor = Some(userId)
      List(RoleAssignmentChange(userId, "c1", "fw", Some("r1"), Set("r2"), RoleSource.HRMS, Some("admin-1"), 1000L))
    }
    override def assignRole(userId: String, frameworkId: String, role: String, ctx: RequestContext,
                            changedBy: Option[String]): RoleAssignment = {
      assignedBy = changedBy
      RoleAssignment(userId, frameworkId, Some(role), Set.empty, RoleSource.HRMS, 0L)
    }
    override def roleRead(frameworkId: String, roleId: Option[String], ctx: RequestContext): List[RoleDefinition] =
      List(RoleDefinition("r1", "Role 1", Set("a"), updatedOn = 5000L))
  }

  private def send(req: Request, svc: StubService): AnyRef = {
    val ops = mock[CassandraOperation]
    val probe = new TestKit(system)
    system.actorOf(Props(new CompetencyActor().configure(ops, svc))).tell(req, probe.testActor)
    probe.receiveOne(FiniteDuration.apply(15, TimeUnit.SECONDS))
  }

  private def request(op: String, params: (String, AnyRef)*): Request = {
    val r = new Request; r.setOperation(op); r.setRequestContext(new RequestContext())
    params.foreach { case (k, v) => r.put(k, v) }
    r
  }

  private def stub() = new StubService(mock[CassandraOperation])

  "roleHistoryRead" should "read the caller's own history" in {
    val svc = stub()
    val res = send(request("roleHistoryRead", "userId" -> "u1"), svc).asInstanceOf[Response].getResult
    svc.askedFor shouldBe Some("u1")
    res.get("count") shouldBe Integer.valueOf(1)
    val row = res.get("history").asInstanceOf[util.List[util.Map[String, AnyRef]]].get(0)
    row.get("assignedRole") shouldBe "r1"
    row.get("changedBy") shouldBe "admin-1"
    row.get("changedOn") shouldBe new util.Date(1000L)
  }

  "userRoleHistoryRead" should "require historyUserId" in {
    send(request("userRoleHistoryRead"), stub()).asInstanceOf[ProjectCommonException]
      .getErrorResponseCode shouldBe 400
  }

  it should "read the named learner's history" in {
    val svc = stub()
    send(request("userRoleHistoryRead", "historyUserId" -> "u9"), svc)
    svc.askedFor shouldBe Some("u9")
  }

  "roleAssign" should "pass changedBy through to the service" in {
    val svc = stub()
    send(request("roleAssign", "frameworkId" -> "fw", "assignUserId" -> "u2", "role" -> "r1",
      "changedBy" -> "admin-1"), svc)
    svc.assignedBy shouldBe Some("admin-1")
  }

  "roleDefRead" should "include when each role was last updated" in {
    val res = send(request("roleDefRead", "frameworkId" -> "fw"), stub()).asInstanceOf[Response].getResult
    val row = res.get("roles").asInstanceOf[util.List[util.Map[String, AnyRef]]].get(0)
    row.get("updatedOn") shouldBe new util.Date(5000L)
  }
}
