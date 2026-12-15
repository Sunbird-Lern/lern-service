package org.sunbird.viewer.util

object ProgressionPolicy {

  def levelOf(course: String, ancestorsOf: String => List[String], root: String): Option[String] =
    ancestorsOf(course).filterNot(_ == root).lastOption

  def coursesOfLevel(level: String, trackable: List[String],
                     ancestorsOf: String => List[String], root: String): List[String] =
    trackable.filter(c => levelOf(c, ancestorsOf, root).contains(level))

  def orderedLevels(trackable: List[String],
                    ancestorsOf: String => List[String], root: String): List[String] =
    trackable.flatMap(c => levelOf(c, ancestorsOf, root)).distinct

  def levelByCourse(trackable: List[String], ancestorsOf: String => List[String], root: String): Map[String, String] =
    trackable.flatMap(c => levelOf(c, ancestorsOf, root).map(c -> _)).toMap

  def orderedLevels(trackable: List[String], levelByCourse: Map[String, String]): List[String] =
    trackable.flatMap(levelByCourse.get).distinct

  def coursesOfLevel(level: String, trackable: List[String], levelByCourse: Map[String, String]): List[String] =
    trackable.filter(c => levelByCourse.get(c).contains(level))

  // Adaptive: every skill the course teaches was proven by the pre-assessment. PriorLearning: the course was completed before. Assessments are never waived.
  def computeOptionalNodes(policy: String,
                           courses: List[String],
                           skillsByCourse: Map[String, List[String]],
                           assessmentCourses: Set[String],
                           held: Set[String],
                           priorCompleted: Set[String] = Set.empty): Set[String] = {
    val waivable = courses.filterNot(assessmentCourses.contains)
    policy match {
      case p if "Adaptive".equalsIgnoreCase(p) =>
        waivable.filter { c => val skills = skillsByCourse.getOrElse(c, Nil); skills.nonEmpty && skills.forall(held.contains) }.toSet
      case p if "PriorLearning".equalsIgnoreCase(p) => waivable.filter(priorCompleted.contains).toSet
      case _ => Set.empty
    }
  }
}
