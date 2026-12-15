package org.sunbird.viewer.competency

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RoleResolverSpec extends AnyFlatSpec with Matchers {

  private val frontend = "frontend_skills_v2"
  private val backend = "backend_skills"

  private def row(fw: String, current: Option[String], targets: String*) =
    RoleAssignment("u1", fw, current, targets.toSet, if (current.isDefined) RoleSource.HRMS else RoleSource.SELF, 0L)

  private val frontRow = row(frontend, Some("junior-frontend"), "async-dev")
  private val backRow = row(backend, None, "api-developer")
  private val asha = List(frontRow, backRow)

  "current" should "find the row holding the current role" in {
    RoleResolver.current(asha) shouldBe Some(frontRow)
    RoleResolver.current(List(backRow)) shouldBe None
  }

  "updateFramework" should "use the requested framework" in {
    RoleResolver.updateFramework(asha, Some(backend)) shouldBe Some(backend)
  }

  it should "default to the current role's framework" in {
    RoleResolver.updateFramework(asha, None) shouldBe Some(frontend)
  }

  it should "default to the only framework when there is no current role" in {
    RoleResolver.updateFramework(List(backRow), None) shouldBe Some(backend)
  }

  it should "give nothing for several frameworks and no current role" in {
    RoleResolver.updateFramework(List(row(frontend, None, "x"), backRow), None) shouldBe None
  }

  "targetsFor" should "use the requested targets, else the framework's existing ones" in {
    RoleResolver.targetsFor(asha, backend, None) shouldBe Set("api-developer")
    RoleResolver.targetsFor(asha, backend, Some(Set("x"))) shouldBe Set("x")
    RoleResolver.targetsFor(asha, "other", None) shouldBe Set.empty
  }

  "gapScope" should "cover the current role and every target across frameworks" in {
    RoleResolver.gapScope(asha, None, None) shouldBe Some(GapScope(frontend, Some(frontend -> "junior-frontend"),
      List(backend -> "api-developer", frontend -> "async-dev")))
  }

  it should "cover only the requested framework" in {
    RoleResolver.gapScope(asha, Some(backend), None) shouldBe Some(GapScope(backend, None, List(backend -> "api-developer")))
  }

  it should "measure only an explicit role" in {
    RoleResolver.gapScope(asha, None, Some("lead")) shouldBe Some(GapScope(frontend, Some(frontend -> "lead"), Nil))
  }

  it should "give nothing when the learner has no roles" in {
    RoleResolver.gapScope(Nil, None, None) shouldBe None
  }

  "recommendTarget" should "prefer a target in the current role's framework" in {
    RoleResolver.recommendTarget(asha, None, None) shouldBe Some(frontend -> "async-dev")
  }

  it should "fall back to a target in another framework" in {
    RoleResolver.recommendTarget(List(row(frontend, Some("junior-frontend")), backRow), None, None) shouldBe
      Some(backend -> "api-developer")
  }

  it should "fall back to the current role when there are no targets" in {
    RoleResolver.recommendTarget(List(row(frontend, Some("junior-frontend"))), None, None) shouldBe
      Some(frontend -> "junior-frontend")
  }

  it should "place an explicit role in the requested, else the current role's, framework" in {
    RoleResolver.recommendTarget(asha, None, Some("x")) shouldBe Some(frontend -> "x")
    RoleResolver.recommendTarget(asha, Some(backend), Some("x")) shouldBe Some(backend -> "x")
  }

  it should "give nothing when the learner has no roles" in {
    RoleResolver.recommendTarget(Nil, None, None) shouldBe None
  }
}
