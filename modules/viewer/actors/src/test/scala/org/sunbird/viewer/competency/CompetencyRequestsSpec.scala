package org.sunbird.viewer.competency

import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.keys.JsonKey
import org.sunbird.request.Request

class CompetencyRequestsSpec extends AnyFlatSpec with Matchers {

  private def claims(roles: AnyRef): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef](); m.put("roles", roles); m
  }

  private def role(name: String): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef](); m.put("role", name); m
  }

  private def request(body: (String, AnyRef)*): Request = {
    val r = new Request
    val ctx = new util.HashMap[String, AnyRef]()
    ctx.put(JsonKey.REQUESTED_BY, "caller")
    r.setContext(ctx)
    body.foreach { case (k, v) => r.put(k, v) }
    r
  }

  "isAdmin" should "accept an org or system admin" in {
    CompetencyRequests.isAdmin(claims(util.Arrays.asList(role("PUBLIC"), role("ORG_ADMIN")))) shouldBe true
    CompetencyRequests.isAdmin(claims(util.Arrays.asList(role("SYSTEM_ADMIN")))) shouldBe true
  }

  it should "refuse anyone else, and claims it cannot read" in {
    CompetencyRequests.isAdmin(claims(util.Arrays.asList(role("PUBLIC")))) shouldBe false
    CompetencyRequests.isAdmin(claims("ORG_ADMIN")) shouldBe false
    CompetencyRequests.isAdmin(claims(util.Arrays.asList("ORG_ADMIN"))) shouldBe false
    CompetencyRequests.isAdmin(null) shouldBe false
  }

  "authUserId" should "prefer requestedFor over requestedBy" in {
    val ctx = new util.HashMap[String, AnyRef]()
    ctx.put(JsonKey.REQUESTED_BY, "by")
    CompetencyRequests.authUserId(ctx) shouldBe "by"
    ctx.put(JsonKey.REQUESTED_FOR, "for")
    CompetencyRequests.authUserId(ctx) shouldBe "for"
  }

  "forSelf" should "take the user from the token, not the body" in {
    CompetencyRequests.forSelf(request(JsonKey.USER_ID -> "other")).get(JsonKey.USER_ID) shouldBe "caller"
  }

  "forLearnerRoleUpdate" should "act as the caller and drop currentRole" in {
    val r = CompetencyRequests.forLearnerRoleUpdate(request(JsonKey.USER_ID -> "other", "currentRole" -> "boss",
      "source" -> "HRMS", "changedBy" -> "someone"))
    r.get(JsonKey.USER_ID) shouldBe "caller"
    r.getRequest.containsKey("currentRole") shouldBe false
    r.get("source") shouldBe "SELF"
    r.get("changedBy") shouldBe "caller"
  }

  "stampCaller" should "overwrite a body changedBy" in {
    CompetencyRequests.stampCaller(request("changedBy" -> "someone")).get("changedBy") shouldBe "caller"
  }

  "forHrmsRoleUpdate" should "act on roleUserId as HRMS with no caller" in {
    val r = CompetencyRequests.forHrmsRoleUpdate(request("roleUserId" -> "u2", "changedBy" -> "someone"))
    r.get(JsonKey.USER_ID) shouldBe "u2"
    r.get("source") shouldBe "HRMS"
    r.getRequest.containsKey("changedBy") shouldBe false
  }

  it should "leave userId alone without roleUserId" in {
    CompetencyRequests.forHrmsRoleUpdate(request(JsonKey.USER_ID -> "u3")).get(JsonKey.USER_ID) shouldBe "u3"
  }

  "forRoleList" should "carry the framework from the path" in {
    CompetencyRequests.forRoleList(request(), "fw").get("frameworkId") shouldBe "fw"
  }
}
