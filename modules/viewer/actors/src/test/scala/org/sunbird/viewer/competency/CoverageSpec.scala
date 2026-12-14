package org.sunbird.viewer.competency

import java.lang.reflect.{InvocationHandler, Method, Proxy}

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.request.RequestContext
import org.sunbird.viewer.util.{LpMeta, LpPolicyUtil, NodeMeta}

// Coverage reports a programme against a role, and fails clearly when there is nothing to measure against.
class CoverageSpec extends AnyFlatSpec with Matchers {

  private val framework =
    """{"result":{"framework":{"identifier":"fw","objectType":"CompetencyFramework",
       "categories":[{"code":"competency","terms":[{"code":"area","children":[{"code":"a"},{"code":"b"}]}]}]}}}"""

  private val noDb = Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[CassandraOperation]),
    new InvocationHandler {
      override def invoke(p: AnyRef, m: Method, a: Array[AnyRef]): AnyRef = throw new UnsupportedOperationException(m.getName)
    }).asInstanceOf[CassandraOperation]

  private def service(meta: LpMeta, targetRole: Option[String] = Some("r1")): CompetencyService = {
    CompetencyFrameworkUtil.invalidate("")
    val lp = new LpPolicyUtil {
      override def lpMeta(rootId: String, ctx: RequestContext): LpMeta = meta
      override def coursesOf(m: LpMeta): List[String] = List("c1")
      override def questionsIn(m: LpMeta): List[String] = Nil
    }
    new CompetencyService(noDb, "ks", lp) {
      override protected def newFrameworkUtil(dao: CompetencyDao): CompetencyFrameworkUtil =
        new CompetencyFrameworkUtil((_, _) => RoleIndex(Map("r1" -> Set("a", "b")), Set.empty)) {
          override protected def fetchFramework(frameworkId: String): String = framework
          override def targetRoleOf(collectionId: String, ctx: RequestContext): Option[String] = targetRole
          override def claimsOf(nodeIds: List[String], skillField: String, ctx: RequestContext): Map[String, List[String]] =
            Map("c1" -> List("a"))
        }
    }
  }

  private val lpWithFw = LpMeta("Strict", "fw", Map.empty[String, NodeMeta])

  "coverage" should "report which required skills nothing teaches" in {
    val r = service(lpWithFw).coverage("lp1", None, null)
    r.rows.map(row => row.skillId -> row.status) shouldBe List("a" -> GapCalculator.COVERED, "b" -> GapCalculator.NOT_COVERED)
  }

  it should "reject a collection that declares no competency framework" in {
    intercept[IllegalArgumentException](service(LpMeta("Strict", "", Map.empty[String, NodeMeta])).coverage("lp1", None, null))
      .getMessage should include("declares no competencyFramework")
  }

  it should "reject a role the framework does not have" in {
    intercept[IllegalArgumentException](service(lpWithFw).coverage("lp1", Some("nope"), null))
      .getMessage should include("No such role")
  }

  it should "fail rather than report nothing when the collection could not be read" in {
    intercept[IllegalStateException](service(lpWithFw.copy(loaded = false)).coverage("lp1", None, null))
  }

  it should "still report what is taught when no role is declared or given" in {
    service(lpWithFw, targetRole = None).coverage("lp1", None, null).taught shouldBe Set("a")
  }
}
