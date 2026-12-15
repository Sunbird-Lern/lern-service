package org.sunbird.viewer.actor

import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.exception.ProjectCommonException
import org.sunbird.request.Request

class CompetencyParamsSpec extends AnyFlatSpec with Matchers {

  private def request(params: (String, AnyRef)*): Request = {
    val r = new Request
    params.foreach { case (k, v) => r.put(k, v) }
    r
  }

  "str" should "trim and treat blank as absent" in {
    CompetencyParams.str(request("k" -> " v "), "k") shouldBe Some("v")
    CompetencyParams.str(request("k" -> "  "), "k") shouldBe None
    CompetencyParams.str(request(), "k") shouldBe None
  }

  "require" should "answer 400 naming the missing key" in {
    val e = intercept[ProjectCommonException](CompetencyParams.require(request("k" -> " "), "k"))
    e.getErrorResponseCode shouldBe 400
    e.getMessage shouldBe "Missing mandatory parameter: k"
    CompetencyParams.require(request("k" -> "v"), "k") shouldBe "v"
  }

  "strings" should "trim, drop blanks and ignore a value that is not a list" in {
    CompetencyParams.strings(request("k" -> util.Arrays.asList(" a ", "", "b")), "k") shouldBe Set("a", "b")
    CompetencyParams.strings(request("k" -> "a"), "k") shouldBe Set.empty
    CompetencyParams.strings(request(), "k") shouldBe Set.empty
  }

  "optStrings" should "tell an absent list from an empty one" in {
    CompetencyParams.optStrings(request(), "k") shouldBe None
    CompetencyParams.optStrings(request("k" -> new util.ArrayList[String]()), "k") shouldBe Some(Set.empty)
    CompetencyParams.optStrings(request("k" -> util.Arrays.asList(" devops ")), "k") shouldBe Some(Set("devops"))
  }

  "flag" should "read true in any case" in {
    CompetencyParams.flag(request("k" -> "true"), "k") shouldBe true
    CompetencyParams.flag(request("k" -> "TRUE"), "k") shouldBe true
    CompetencyParams.flag(request("k" -> java.lang.Boolean.TRUE), "k") shouldBe true
    CompetencyParams.flag(request("k" -> "false"), "k") shouldBe false
    CompetencyParams.flag(request(), "k") shouldBe false
  }

  "longOr" should "read a number, else the default" in {
    CompetencyParams.longOr(request("k" -> Integer.valueOf(42)), "k", 7L) shouldBe 42L
    CompetencyParams.longOr(request("k" -> "42"), "k", 7L) shouldBe 7L
    CompetencyParams.longOr(request(), "k", 7L) shouldBe 7L
  }
}
