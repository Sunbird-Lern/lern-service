package org.sunbird.viewer.competency

import java.lang.reflect.{InvocationHandler, Method, Proxy}

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.request.RequestContext

class AssessedSkillsSpec extends AnyFlatSpec with Matchers {

  private val ctx = new RequestContext()
  private val ops = Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[CassandraOperation]),
    new InvocationHandler { override def invoke(p: AnyRef, m: Method, a: Array[AnyRef]): AnyRef = null })
    .asInstanceOf[CassandraOperation]

  private def ev(skill: String, sourceType: String, sourceId: String, batchId: String, revoked: Boolean = false) =
    Evidence("u1", skill, s"$skill-$sourceId", "fw", sourceType, sourceId, batchId, None, None, None, None, 1L, revoked)

  private def serviceWith(rows: List[Evidence]): CompetencyService = new CompetencyService(ops, "ks") {
    override protected def newDao(): CompetencyDao = new CompetencyDao(ops, "ks") {
      override def evidenceOfUser(userId: String, ctx: RequestContext): List[Evidence] = rows
    }
  }

  "assessedSkills" should "count only this batch's pre-assessment, not prior learning" in {
    val svc = serviceWith(List(
      ev("a", SourceType.ASSESSMENT, "qs1", "b1"),
      ev("b", SourceType.ASSESSMENT, "qs1", "other-batch"),
      ev("c", SourceType.ASSESSMENT, "qs-elsewhere", "b1"),
      ev("d", SourceType.COURSE, "course-1", "b1"),
      ev("e", SourceType.EXTERNAL, "qs1", "b1"),
      ev("f", SourceType.ASSESSMENT, "qs1", "b1", revoked = true)))
    svc.assessedSkills("u1", "b1", List("qs1"), ctx) shouldBe Set("a")
  }

  it should "be empty when the LP has no question sets" in {
    serviceWith(List(ev("a", SourceType.ASSESSMENT, "qs1", "b1"))).assessedSkills("u1", "b1", Nil, ctx) shouldBe empty
  }
}
