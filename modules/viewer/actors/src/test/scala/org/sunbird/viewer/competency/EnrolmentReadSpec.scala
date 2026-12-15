package org.sunbird.viewer.competency

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.keys.JsonKey
import org.sunbird.response.Response

// Enrolment rows come back camel-cased (completedOn), so reprojection must read that spelling too.
class EnrolmentReadSpec extends AnyFlatSpec with Matchers {

  private def daoReturning(row: util.Map[String, AnyRef]): CompetencyDao = {
    val handler = new InvocationHandler {
      override def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef = {
        val r = new Response()
        r.put(JsonKey.RESPONSE, util.Arrays.asList(row))
        r
      }
    }
    new CompetencyDao(Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[CassandraOperation]), handler)
      .asInstanceOf[CassandraOperation], "ks")
  }

  private def row(dateKey: String): util.Map[String, AnyRef] = {
    val r = new util.HashMap[String, AnyRef]()
    r.put("courseId", "c1"); r.put("batchId", "b1"); r.put("status", Integer.valueOf(2))
    r.put(dateKey, new util.Date(42000L))
    r
  }

  "enrolmentsOf" should "read the completion date as the driver returns it" in {
    daoReturning(row("completedOn")).enrolmentsOf("u1", null).map(_.completedOn) shouldBe List(42000L)
  }

  it should "still read the raw column name" in {
    daoReturning(row("completedon")).enrolmentsOf("u1", null).map(_.completedOn) shouldBe List(42000L)
  }
}
