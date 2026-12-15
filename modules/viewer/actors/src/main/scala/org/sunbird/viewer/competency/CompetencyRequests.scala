package org.sunbird.viewer.competency

import java.util

import org.sunbird.keys.JsonKey
import org.sunbird.request.Request

import scala.collection.JavaConverters._

// Shapes competency requests in the controllers; each method changes the request and returns it.
object CompetencyRequests {

  val ADMIN_ROLES: Set[String] = Set("ORG_ADMIN", "SYSTEM_ADMIN")

  def isAdmin(claims: util.Map[String, AnyRef]): Boolean =
    Option(claims).map(_.get("roles")).exists {
      case roles: util.List[_] => roles.asScala.exists {
        case r: util.Map[_, _] => Option(r.get("role")).exists(n => ADMIN_ROLES.contains(n.toString))
        case _ => false
      }
      case _ => false
    }

  def authUserId(context: util.Map[String, AnyRef]): String =
    context.getOrDefault(JsonKey.REQUESTED_FOR, context.get(JsonKey.REQUESTED_BY)).asInstanceOf[String]

  def forSelf(r: Request): Request = {
    r.getRequest.put(JsonKey.USER_ID, authUserId(r.getContext))
    r
  }

  // the role a learner holds is an assignment, so the learner route can only set targets
  def forLearnerRoleUpdate(r: Request): Request = {
    forSelf(r)
    r.getRequest.remove("currentRole")
    r.getRequest.put("source", RoleSource.SELF)
    stampCaller(r)
  }

  def stampCaller(r: Request): Request = {
    r.getRequest.put("changedBy", authUserId(r.getContext))
    r
  }

  def forHrmsRoleUpdate(r: Request): Request = {
    Option(r.getRequest.get("roleUserId")).foreach(u => r.getRequest.put(JsonKey.USER_ID, u))
    r.getRequest.put("source", RoleSource.HRMS)
    r.getRequest.remove("changedBy")
    r
  }

  def forRoleList(r: Request, frameworkId: String): Request = {
    r.getRequest.put("frameworkId", frameworkId)
    r
  }
}
