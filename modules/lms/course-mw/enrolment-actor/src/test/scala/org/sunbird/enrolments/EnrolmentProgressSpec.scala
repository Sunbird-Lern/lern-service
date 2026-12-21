package org.sunbird.enrolments

import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

// The rollup and the LP engine store status and percentage; the list must not recompute them in another unit.
class EnrolmentProgressSpec extends AnyFlatSpec with Matchers {

  private def row(kv: (String, AnyRef)*): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef](); kv.foreach { case (k, v) => m.put(k, v) }; m
  }

  "fillProgressData" should "keep a completed Learning Path's stored figures" in {
    // progress counts LP courses (3), leafNodesCount counts leaves (7)
    val lp = row("progress" -> Integer.valueOf(3), "status" -> Integer.valueOf(2), "completionPercentage" -> Integer.valueOf(100))
    CourseEnrolmentActor.fillProgressData(lp, 3, 7)
    lp.get("status") shouldBe Integer.valueOf(2)
    lp.get("completionPercentage") shouldBe Integer.valueOf(100)
  }

  it should "accept the stored percentage in either casing" in {
    val r = row("status" -> Integer.valueOf(1), "completionpercentage" -> Integer.valueOf(66))
    CourseEnrolmentActor.fillProgressData(r, 2, 7)
    r.containsKey("completionPercentage") shouldBe false
  }

  it should "derive them for a row that stores neither" in {
    val r = row()
    CourseEnrolmentActor.fillProgressData(r, 1, 4)
    r.get("status") shouldBe Integer.valueOf(1)
    r.get("completionPercentage") shouldBe Integer.valueOf(25)
  }

  it should "derive a finished course as complete" in {
    val r = row()
    CourseEnrolmentActor.fillProgressData(r, 4, 4)
    r.get("status") shouldBe Integer.valueOf(2)
    r.get("completionPercentage") shouldBe Integer.valueOf(100)
  }
}
