package org.sunbird.viewer.competency

import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

// A failed search must not be cached as "no framework" or "no skills".
class CompetencyFrameworkUtilCacheSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  override def beforeEach(): Unit = CompetencyFrameworkUtil.invalidate("")

  private class Scripted(replies: Option[String]*) extends CompetencyFrameworkUtil((_, _) => RoleIndex(Map.empty, Set.empty)) {
    private val queue = scala.collection.mutable.Queue(replies: _*)
    var calls = 0
    override protected def searchByIds(ids: List[String], fields: List[String]): Option[String] = {
      calls += 1; queue.dequeue()
    }
  }

  private def hit(field: String, value: String) =
    s"""{"result":{"content":[{"identifier":"c1","$field":$value,"primaryCategory":"Course"}]}}"""

  "frameworkOf" should "search again after a failed search" in {
    val util = new Scripted(None, Some(hit("competencyFramework", "\"fw1\"")))
    util.frameworkOf("c1", null) shouldBe None
    util.frameworkOf("c1", null) shouldBe Some("fw1")
    util.calls shouldBe 2
  }

  it should "cache a successful answer" in {
    val util = new Scripted(Some(hit("competencyFramework", "\"fw1\"")))
    util.frameworkOf("c1", null) shouldBe Some("fw1")
    util.frameworkOf("c1", null) shouldBe Some("fw1")
    util.calls shouldBe 1
  }

  "claimsOf" should "search again after a failed search" in {
    val util = new Scripted(None, Some(hit("skill", "[\"a\"]")))
    util.claimsOf(List("c1"), "skill", null) shouldBe Map.empty
    util.claimsOf(List("c1"), "skill", null) shouldBe Map("c1" -> List("a"))
    util.calls shouldBe 2
  }

  it should "still cache a node that has no skills" in {
    val util = new Scripted(Some("""{"result":{"content":[]}}"""))
    util.claimsOf(List("c1"), "skill", null) shouldBe Map.empty
    util.claimsOf(List("c1"), "skill", null) shouldBe Map.empty
    util.calls shouldBe 1
  }

  "questionsOf" should "list a question set's child nodes" in {
    val util = new Scripted(Some("""{"result":{"QuestionSet":[{"identifier":"qs1","childNodes":["q1","q2"]}]}}"""))
    util.questionsOf("qs1", null) shouldBe Some(List("q1", "q2"))
    util.questionsOf("qs1", null) shouldBe Some(List("q1", "q2"))
    util.calls shouldBe 1
  }

  it should "search again after a failed search, and report it as unreadable" in {
    val util = new Scripted(None, Some("""{"result":{"QuestionSet":[{"identifier":"qs1","childNodes":["q1"]}]}}"""))
    util.questionsOf("qs1", null) shouldBe None
    util.questionsOf("qs1", null) shouldBe Some(List("q1"))
    util.calls shouldBe 2
  }

  it should "report a question set the search does not return as unreadable" in {
    val util = new Scripted(Some("""{"result":{"count":0}}"""))
    util.questionsOf("qs1", null) shouldBe None
  }
}
