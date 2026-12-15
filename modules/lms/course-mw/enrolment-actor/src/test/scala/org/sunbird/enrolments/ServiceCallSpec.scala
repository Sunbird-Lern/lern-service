package org.sunbird.enrolments

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import com.fasterxml.jackson.databind.ObjectMapper
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.request.RequestContext

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

class ServiceCallSpec extends AnyFlatSpec with Matchers {

  private val ec = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(2))

  private def call(statuses: Int*): (ServiceCall, AtomicInteger) = {
    val calls = new AtomicInteger()
    val replies = statuses.toVector
    (new ServiceCall((_, _, _) => replies(math.min(calls.getAndIncrement(), replies.size - 1)), ec, retryBackoffMs = 1L), calls)
  }

  private def fire(c: ServiceCall): Boolean =
    Await.result(c.fire("http://x/y", "{}", "test", new RequestContext()), 5.seconds)

  "fire" should "send once when the call succeeds" in {
    val (c, calls) = call(200)
    fire(c) shouldBe true
    calls.get shouldBe 1
  }

  it should "retry once after a failure" in {
    val (c, calls) = call(503, 200)
    fire(c) shouldBe true
    calls.get shouldBe 2
  }

  it should "give up after the retry and report the failure" in {
    val (c, calls) = call(-1, 500)
    fire(c) shouldBe false
    calls.get shouldBe 2
  }

  it should "treat an exception from the call as a failure" in {
    val c = new ServiceCall((_, _, _) => throw new RuntimeException("down"), ec, retryBackoffMs = 1L)
    fire(c) shouldBe false
  }

  it should "return before the call completes" in {
    val release = new CountDownLatch(1)
    val c = new ServiceCall((_, _, _) => { release.await(5, TimeUnit.SECONDS); 200 }, ec)
    val f = c.fire("http://x/y", "{}", "test", new RequestContext())
    f.isCompleted shouldBe false
    release.countDown()
    Await.result(f, 5.seconds) shouldBe true
  }

  "learnerBody" should "escape the values it carries" in {
    val body = new ObjectMapper().readTree(ServiceCall.learnerBody("u\"1", "c1", "b1"))
    body.at("/request/userId").asText shouldBe "u\"1"
    body.at("/request/batchId").asText shouldBe "b1"
  }
}
