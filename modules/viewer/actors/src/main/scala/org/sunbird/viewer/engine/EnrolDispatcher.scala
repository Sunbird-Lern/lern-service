package org.sunbird.viewer.engine

import org.apache.pekko.actor.{ActorContext, ActorRef}
import org.sunbird.common.ProjectUtil
import org.sunbird.enrolments.ServiceCall
import org.sunbird.keys.JsonKey
import org.sunbird.logging.LoggerUtil
import org.sunbird.request.{Request, RequestContext}

trait EnrolDispatcher {
  def enrol(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit
}

object EnrolDispatcher {
  private def isMonolith: Boolean = !"distributed".equalsIgnoreCase(ProjectUtil.getConfigValue("deployment_mode"))
  def apply(context: ActorContext): EnrolDispatcher =
    if (isMonolith) new MonolithEnrolDispatcher(context) else new HttpEnrolDispatcher(ServiceCall(context.system))
}

class MonolithEnrolDispatcher(context: ActorContext) extends EnrolDispatcher {
  private val logger = new LoggerUtil(classOf[MonolithEnrolDispatcher])
  override def enrol(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit = {
    val req = new Request()
    req.setRequestContext(ctx)
    req.setRequestId("system")
    req.getContext.put(JsonKey.REQUEST_ID, "system")
    req.setOperation("enrol")
    req.put(JsonKey.USER_ID, userId); req.put(JsonKey.COURSE_ID, courseId); req.put(JsonKey.BATCH_ID, batchId)
    val path = Option(ProjectUtil.getConfigValue("enrolment_actor_path")).filter(_.nonEmpty).getOrElse("/user/course-enrolment-actor")
    context.actorSelection(path).tell(req, ActorRef.noSender)
    // a fire-and-forget tell: a rejection inside the enrolment actor never comes back here
    logger.info(ctx, s"viewer.lp: enrol sent (result unobserved) | user=$userId course=$courseId batch=$batchId mode=monolith")
  }
}

// fired off the aggregator's thread, so a slow or busy enrolment service never holds up a learner's rollups
class HttpEnrolDispatcher(call: ServiceCall) extends EnrolDispatcher {
  private val logger = new LoggerUtil(classOf[HttpEnrolDispatcher])
  override def enrol(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit = {
    val base = Option(ProjectUtil.getConfigValue("enrolment_service_base_url")).filter(_.nonEmpty).getOrElse("http://lern-service:9000")
    call.fire(base + "/private/v1/course/enroll", ServiceCall.learnerBody(userId, courseId, batchId),
      s"viewer.lp: enrol user=$userId course=$courseId batch=$batchId", ctx)
    logger.info(ctx, s"viewer.lp: enrol dispatched | user=$userId course=$courseId batch=$batchId mode=distributed")
  }
}
