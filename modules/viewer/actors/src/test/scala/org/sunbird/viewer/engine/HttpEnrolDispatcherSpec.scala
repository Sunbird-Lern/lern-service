package org.sunbird.viewer.engine

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import com.fasterxml.jackson.databind.ObjectMapper
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.enrolments.ServiceCall
import org.sunbird.request.RequestContext

import scala.concurrent.ExecutionContext

// Distributed-mode enrolment must not hold the aggregator while the enrolment service answers.
class HttpEnrolDispatcherSpec extends AnyFlatSpec with Matchers {

  private val ec = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(2))

  "enrol" should "return before the enrolment call completes, then post the learner" in {
    val release = new CountDownLatch(1)
    val sent = new CountDownLatch(1)
    @volatile var posted: (String, String) = null
    val call = new ServiceCall((url, body, _) => { release.await(5, TimeUnit.SECONDS); posted = (url, body); sent.countDown(); 200 }, ec)

    val started = System.nanoTime()
    new HttpEnrolDispatcher(call).enrol("u1", "c1", "b1:c1", new RequestContext())
    (System.nanoTime() - started) should be < TimeUnit.SECONDS.toNanos(1)
    posted shouldBe null

    release.countDown()
    sent.await(5, TimeUnit.SECONDS) shouldBe true
    posted._1 should endWith("/private/v1/course/enroll")
    new ObjectMapper().readTree(posted._2).at("/request/batchId").asText shouldBe "b1:c1"
  }
}
