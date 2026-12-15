package org.sunbird.enrolments

import java.util

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.pekko.actor.ActorSystem
import org.sunbird.common.ProjectUtil
import org.sunbird.http.HttpClientUtil
import org.sunbird.logging.LoggerUtil
import org.sunbird.request.RequestContext

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

// A service-to-service POST run off the calling actor's thread: an actor never waits on the other service.
class ServiceCall(post: (String, String, RequestContext) => Int, ec: ExecutionContext, retryBackoffMs: Long = 1000L) {

  private val logger = new LoggerUtil(classOf[ServiceCall])

  private def ok(status: Int): Boolean = status >= 200 && status < 300

  // retries once; a call that still fails is logged, and the caller's next event re-sends it
  def fire(url: String, body: String, what: String, ctx: RequestContext): Future[Boolean] = Future {
    val first = Try(post(url, body, ctx)).getOrElse(-1)
    val status = if (ok(first)) first else { Thread.sleep(retryBackoffMs); Try(post(url, body, ctx)).getOrElse(-1) }
    if (ok(status)) logger.info(ctx, s"$what: sent | status=$status url=$url")
    else logger.error(ctx, s"$what: failed after a retry | status=$status url=$url", null)
    ok(status)
  }(ec)
}

object ServiceCall {
  val DispatcherId = "pekko.actor.blocking-io-dispatcher"

  private val mapper = new ObjectMapper()

  private def timeoutMs: Int =
    Option(ProjectUtil.getConfigValue("service_call_timeout_ms")).map(_.trim).filter(_.nonEmpty).map(_.toInt).getOrElse(10000)

  // falls back to the system dispatcher where the blocking pool is not configured
  def executor(system: ActorSystem): ExecutionContext =
    if (system.dispatchers.hasDispatcher(DispatcherId)) system.dispatchers.lookup(DispatcherId) else system.dispatcher

  def apply(system: ActorSystem): ServiceCall = {
    val headers = new util.HashMap[String, String]() {{ put("Content-Type", "application/json") }}
    new ServiceCall((url, body, ctx) => HttpClientUtil.postStatus(url, body, headers, timeoutMs, ctx), executor(system))
  }

  def learnerBody(userId: String, courseId: String, batchId: String): String = {
    val request = new util.HashMap[String, AnyRef]()
    request.put("userId", userId); request.put("courseId", courseId); request.put("batchId", batchId)
    mapper.writeValueAsString(util.Collections.singletonMap("request", request))
  }
}
