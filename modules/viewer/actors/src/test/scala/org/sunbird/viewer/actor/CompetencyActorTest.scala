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

// What each CompetencyActor operation returns today, over a stubbed CompetencyService.
class CompetencyActorTest extends AnyFlatSpec with Matchers with MockFactory {

  val system: ActorSystem = ActorSystem.create("competency-actor-test")

  private val fw = "fw"

  private class StubService(ops: CassandraOperation) extends CompetencyService(ops, "sunbird_courses") {
    var held: List[(SkillEntry, List[Evidence])] = Nil
    var report: CoverageReport = CoverageReport("c1", fw, "r1", 0, Nil, Nil, Set.empty)
    var defs: List[RoleDefinition] = Nil
    var diff: RoleDiff = RoleDiff("r1", Set("a"), Set.empty, Set.empty, Set.empty)
    var diffs: List[RoleDiff] = Nil
    var imported = true
    var failWith: Option[Exception] = None
    val calls = scala.collection.mutable.Map[String, Any]()

    private def fail(): Unit = failWith.foreach(e => throw e)

    override def profile(userId: String, ctx: RequestContext): List[SkillEntry] = { fail(); held.map(_._1) }
    override def profileWithEvidence(userId: String, ctx: RequestContext): List[(SkillEntry, List[Evidence])] = held
    override def coverage(collectionId: String, roleOverride: Option[String], ctx: RequestContext): CoverageReport = {
      calls("coverage") = collectionId -> roleOverride; report
    }
    override def roleRead(frameworkId: String, roleId: Option[String], ctx: RequestContext): List[RoleDefinition] = {
      calls("roleRead") = frameworkId -> roleId; defs
    }
    override def roleUpsert(frameworkId: String, role: RoleDefinition, ctx: RequestContext,
                            reactivate: Boolean): RoleDiff = {
      calls("roleUpsert") = (role, reactivate); diff
    }
    override def roleRetire(frameworkId: String, roleId: String, ctx: RequestContext): RoleDiff = diff
    override def roleImport(frameworkId: String, roles: List[RoleDefinition], dryRun: Boolean,
                            ctx: RequestContext): List[RoleDiff] = {
      calls("roleImport") = (roles, dryRun); diffs
    }
    override def assignRole(userId: String, frameworkId: String, role: String, ctx: RequestContext,
                            changedBy: Option[String]): RoleAssignment =
      RoleAssignment(userId, frameworkId, None, Set("z", "b"), RoleSource.HRMS, 0L)
    override def importExternal(userId: String, frameworkId: String, skillId: String, sourceId: String,
                                issuerId: Option[String], occurredOn: Long,
                                ctx: RequestContext): Boolean = {
      calls("importExternal") = (sourceId, occurredOn); imported
    }
    override def revokeEvidence(userId: String, skillId: String, evidenceId: String, reason: String,
                                ctx: RequestContext): Unit = calls("revokeEvidence") = reason
    override def reproject(userId: String, ctx: RequestContext): Int = 3
    override def invalidate(frameworkId: String, ctx: RequestContext): Unit = calls("invalidate") = frameworkId
    override def updateRole(a: RoleAssignment, ctx: RequestContext, changedBy: Option[String]): Unit =
      calls("updateRole") = a
    override def roles(userId: String, ctx: RequestContext): List[RoleAssignment] = Nil
  }

  private def stub() = new StubService(mock[CassandraOperation])

  private def send(req: Request, svc: StubService): AnyRef = {
    val probe = new TestKit(system)
    system.actorOf(Props(new CompetencyActor().configure(mock[CassandraOperation], svc))).tell(req, probe.testActor)
    probe.receiveOne(FiniteDuration.apply(15, TimeUnit.SECONDS))
  }

  private def request(op: String, params: (String, AnyRef)*): Request = {
    val r = new Request; r.setOperation(op); r.setRequestContext(new RequestContext())
    r.put("userId", "u1")
    params.foreach { case (k, v) => r.put(k, v) }
    r
  }

  private def result(x: AnyRef): util.Map[String, AnyRef] = x.asInstanceOf[Response].getResult

  private def code(x: AnyRef): Int = x.asInstanceOf[ProjectCommonException].getErrorResponseCode

  private def maps(v: AnyRef): List[util.Map[String, AnyRef]] =
    v.asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala.toList

  private val entry = SkillEntry("a", fw, SourceType.COURSE, "e1", 1000L)
  private val withScore = Evidence("u1", "a", "e1", fw, SourceType.ASSESSMENT, "q1", "b1",
    Some(8.0), Some(10.0), None, 2000L)
  private val withoutScore = Evidence("u1", "a", "e2", fw, SourceType.COURSE, "c1", "b1",
    None, None, Some("issuer"), 3000L, revoked = true)

  "profileRead" should "list held skills without evidence by default" in {
    val svc = stub(); svc.held = List(entry -> Nil)
    val res = result(send(request("profileRead"), svc))
    res.get("count") shouldBe Integer.valueOf(1)
    val e = maps(res.get("skills")).head
    e.keySet.asScala shouldBe Set("skillId", "frameworkId", "sourceType", "attainedOn")
    e.get("attainedOn") shouldBe new util.Date(1000L)
  }

  it should "expand evidence when asked, in any case" in {
    val svc = stub(); svc.held = List(entry -> List(withScore, withoutScore))
    val ev = maps(maps(result(send(request("profileRead", "evidence" -> "TRUE"), svc)).get("skills")).head.get("evidence"))
    ev.head.get("score") shouldBe java.lang.Double.valueOf(8.0)
    ev.head.get("maxScore") shouldBe java.lang.Double.valueOf(10.0)
    ev.head.get("revoked") shouldBe java.lang.Boolean.FALSE
    ev(1).containsKey("score") shouldBe false
    ev(1).get("issuerId") shouldBe "issuer"
    ev(1).get("revoked") shouldBe java.lang.Boolean.TRUE
    ev(1).get("occurredOn") shouldBe new util.Date(3000L)
  }

  "coverageRead" should "require collectionId" in {
    code(send(request("coverageRead"), stub())) shouldBe 400
  }

  it should "report coverage with the uncovered skills counted out" in {
    val svc = stub()
    svc.report = CoverageReport("c1", fw, "r1", 2,
      List(CoverageRow("a", List("k1"), GapCalculator.COVERED), CoverageRow("b", Nil, GapCalculator.NOT_COVERED)),
      List("a"), Set("z", "a"))
    val res = result(send(request("coverageRead", "collectionId" -> "c1", "role" -> "r1"), svc))
    svc.calls("coverage") shouldBe ("c1" -> Some("r1"))
    res.get("required") shouldBe Integer.valueOf(2)
    res.get("covered") shouldBe Integer.valueOf(1)
    res.get("notCovered").asInstanceOf[util.List[String]].asScala shouldBe List("b")
    res.get("taught").asInstanceOf[util.List[String]].asScala shouldBe List("a", "z")
    res.get("courses") shouldBe Integer.valueOf(2)
    maps(res.get("coverage")).head.get("taughtBy").asInstanceOf[util.List[String]].asScala shouldBe List("k1")
  }

  "roleList" should "answer 404 when the framework has no roles" in {
    code(send(request("roleList", "frameworkId" -> fw), stub())) shouldBe 404
  }

  it should "list live roles only but name every role" in {
    val svc = stub()
    svc.defs = List(RoleDefinition("r1", "Role One", Set("b", "a")),
      RoleDefinition("r2", "Role Two", Set("c"), status = RoleStatus.RETIRED))
    val res = result(send(request("roleList", "frameworkId" -> fw), svc))
    res.get("roles").asInstanceOf[util.Map[String, util.List[String]]].asScala.mapValues(_.asScala.toList).toMap shouldBe
      Map("r1" -> List("a", "b"))
    res.get("roleNames").asInstanceOf[util.Map[String, String]].asScala shouldBe Map("r1" -> "Role One", "r2" -> "Role Two")
  }

  "roleDefRead" should "return authored roles with their counts" in {
    val svc = stub(); svc.defs = List(RoleDefinition("r1", "Role One", Set("a", "b"), version = 2))
    val res = result(send(request("roleDefRead", "frameworkId" -> fw, "roleId" -> "r1"), svc))
    svc.calls("roleRead") shouldBe (fw -> Some("r1"))
    res.get("count") shouldBe Integer.valueOf(1)
    val row = maps(res.get("roles")).head
    row.get("skillCount") shouldBe Integer.valueOf(2)
    row.get("version") shouldBe Integer.valueOf(2)
    row.containsKey("updatedOn") shouldBe true
    row.get("updatedOn") shouldBe (null: AnyRef)
  }

  "roleUpsert" should "require roleId" in {
    code(send(request("roleUpsert", "frameworkId" -> fw), stub())) shouldBe 400
  }

  it should "pass the trimmed skills, the name and reactivate to the service" in {
    val svc = stub()
    val res = result(send(request("roleUpsert", "frameworkId" -> fw, "roleId" -> "r1",
      "skills" -> util.Arrays.asList(" a ", "", "b"), "reactivate" -> "true"), svc))
    svc.calls("roleUpsert") shouldBe (RoleDefinition("r1", "r1", Set("a", "b")), true)
    res.get("frameworkId") shouldBe fw
    res.get("diff").asInstanceOf[util.Map[String, AnyRef]].get("changed") shouldBe java.lang.Boolean.TRUE
  }

  "roleRetire" should "answer 404 for a role that does not exist" in {
    code(send(request("roleRetire", "frameworkId" -> fw, "roleId" -> "nope"), stub())) shouldBe 404
  }

  it should "report the retired role" in {
    val svc = stub(); svc.diff = RoleDiff("r1", Set.empty, Set.empty, Set.empty, Set.empty, retired = true)
    val diff = result(send(request("roleRetire", "frameworkId" -> fw, "roleId" -> "r1"), svc))
      .get("diff").asInstanceOf[util.Map[String, AnyRef]]
    diff.get("retired") shouldBe java.lang.Boolean.TRUE
  }

  it should "leave retired out of a diff that retires nothing" in {
    val svc = stub()
    val res = send(request("roleUpsert", "frameworkId" -> fw, "roleId" -> "r1"), svc)
    result(res).get("diff").asInstanceOf[util.Map[String, AnyRef]].containsKey("retired") shouldBe false
  }

  "roleImport" should "require roles" in {
    val res = send(request("roleImport", "frameworkId" -> fw, "roles" -> new util.ArrayList[AnyRef]()), stub())
    code(res) shouldBe 400
    res.asInstanceOf[ProjectCommonException].getMessage shouldBe "Missing mandatory parameter: roles"
  }

  it should "require a roleId on every entry" in {
    val role = new util.HashMap[String, AnyRef](); role.put("skills", util.Arrays.asList("a"))
    code(send(request("roleImport", "frameworkId" -> fw, "roles" -> util.Arrays.asList(role)), stub())) shouldBe 400
  }

  it should "pass dryRun and count the changed roles" in {
    val svc = stub()
    svc.diffs = List(RoleDiff("r1", Set("a"), Set.empty, Set.empty, Set.empty),
      RoleDiff("r2", Set.empty, Set.empty, Set("b"), Set.empty))
    val role = new util.HashMap[String, AnyRef]()
    role.put("roleId", "r1"); role.put("name", "Role One"); role.put("skills", util.Arrays.asList(" a"))
    val res = result(send(request("roleImport", "frameworkId" -> fw, "roles" -> util.Arrays.asList(role),
      "dryRun" -> "True"), svc))
    svc.calls("roleImport") shouldBe (List(RoleDefinition("r1", "Role One", Set("a"))), true)
    res.get("dryRun") shouldBe java.lang.Boolean.TRUE
    res.get("changed") shouldBe Integer.valueOf(1)
    maps(res.get("roles")).map(_.get("roleId")) shouldBe List("r1", "r2")
  }

  "roleAssign" should "return the assignment with an empty assignedRole when none is held" in {
    val res = result(send(request("roleAssign", "frameworkId" -> fw, "assignUserId" -> "u2", "role" -> "r1"), stub()))
    res.get("userId") shouldBe "u2"
    res.get("assignedRole") shouldBe ""
    res.get("targetRoles").asInstanceOf[util.List[String]].asScala shouldBe List("b", "z")
    res.get("source") shouldBe RoleSource.HRMS
  }

  "evidenceImport" should "answer 400 when the service cannot place the skill" in {
    val svc = stub(); svc.imported = false
    val res = send(request("evidenceImport", "importUserId" -> "u2", "frameworkId" -> fw, "skillId" -> "a"), svc)
    code(res) shouldBe 400
    res.asInstanceOf[ProjectCommonException].getMessage should include(s"framework=$fw")
  }

  it should "default sourceId and pass a numeric occurredOn through" in {
    val svc = stub()
    send(request("evidenceImport", "importUserId" -> "u2", "frameworkId" -> fw, "skillId" -> "a",
      "occurredOn" -> java.lang.Long.valueOf(42L)), svc)
    svc.calls("importExternal") shouldBe ("external", 42L)
  }

  "evidenceRevoke" should "default the reason" in {
    val svc = stub()
    result(send(request("evidenceRevoke", "revokeUserId" -> "u2", "skillId" -> "a", "evidenceId" -> "e1"), svc))
      .get("status") shouldBe "SUCCESS"
    svc.calls("revokeEvidence") shouldBe "unspecified"
  }

  "reproject" should "report how many skills are held" in {
    val res = result(send(request("reproject", "reprojectUserId" -> "u2"), stub()))
    res.get("held") shouldBe Integer.valueOf(3)
    res.get("status") shouldBe "SUCCESS"
  }

  "cacheInvalidate" should "pass an empty frameworkId when none is given" in {
    val svc = stub()
    send(request("cacheInvalidate"), svc)
    svc.calls("invalidate") shouldBe ""
  }

  "the actor" should "turn a service IllegalArgumentException into a 400 with its message" in {
    val svc = stub(); svc.failWith = Some(new IllegalArgumentException("bad role"))
    val res = send(request("profileRead"), svc)
    code(res) shouldBe 400
    res.asInstanceOf[ProjectCommonException].getMessage shouldBe "bad role"
  }

  it should "reject an unknown operation" in {
    code(send(request("nope"), stub())) shouldBe 400
  }

  "roleUpdate" should "pass the source and the caller through" in {
    val svc = stub()
    send(request("roleUpdate", "frameworkId" -> fw, "targetRoles" -> util.Arrays.asList("r1"), "source" -> "SELF"), svc)
    val a = svc.calls("updateRole").asInstanceOf[RoleAssignment]
    (a.frameworkId, a.targetRoles, a.source, a.currentRole) shouldBe (fw, Set("r1"), "SELF", None)
  }

  it should "trim the target roles and drop blanks" in {
    val svc = stub()
    send(request("roleUpdate", "frameworkId" -> fw, "targetRoles" -> util.Arrays.asList(" devops ", "")), svc)
    svc.calls("updateRole").asInstanceOf[RoleAssignment].targetRoles shouldBe Set("devops")
  }

  "roleUpsert" should "read reactivate in any case" in {
    val svc = stub()
    send(request("roleUpsert", "frameworkId" -> fw, "roleId" -> "r1", "reactivate" -> "TRUE"), svc)
    svc.calls("roleUpsert").asInstanceOf[(RoleDefinition, Boolean)]._2 shouldBe true
  }
}
