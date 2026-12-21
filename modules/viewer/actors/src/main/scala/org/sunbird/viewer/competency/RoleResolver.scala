package org.sunbird.viewer.competency

// Which framework and role a learner request applies to, from the learner's user_role rows.
object RoleResolver {

  def current(rows: List[RoleAssignment]): Option[RoleAssignment] = rows.find(_.currentRole.isDefined)

  // without a requested framework: the current role's, else the learner's only one
  def updateFramework(rows: List[RoleAssignment], requested: Option[String]): Option[String] =
    requested
      .orElse(current(rows).map(_.frameworkId))
      .orElse(if (rows.size == 1) Some(rows.head.frameworkId) else None)

  def targetsFor(rows: List[RoleAssignment], frameworkId: String, requested: Option[Set[String]]): Set[String] =
    requested.getOrElse(rows.find(_.frameworkId == frameworkId).map(_.targetRoles).getOrElse(Set.empty))

  def gapScope(rows: List[RoleAssignment], requested: Option[String], explicitRole: Option[String]): Option[GapScope] = {
    val scope = inScope(rows, requested)
    val currentRow = current(scope)
    val frameworkId = requested.orElse(currentRow.map(_.frameworkId)).orElse(rows.headOption.map(_.frameworkId))
    frameworkId.filter(_.nonEmpty).map { fw =>
      val currentRole = explicitRole.map(fw -> _).orElse(currentRow.flatMap(roleOf))
      val targets = if (explicitRole.isDefined) Nil else targetsOf(scope.sortBy(_.frameworkId))
      GapScope(fw, currentRole, targets)
    }
  }

  // a target in the current role's framework first, then any target, then the current role
  def recommendTarget(rows: List[RoleAssignment], requested: Option[String],
                      explicitRole: Option[String]): Option[(String, String)] = {
    val currentFw = current(rows).map(_.frameworkId)
    val picked = explicitRole match {
      case Some(r) => requested.orElse(currentFw).orElse(rows.headOption.map(_.frameworkId)).map(_ -> r)
      case None =>
        val scope = inScope(rows, requested)
        targetsOf(scope.sortBy(r => (!currentFw.contains(r.frameworkId), r.frameworkId))).headOption
          .orElse(current(scope).flatMap(roleOf))
    }
    picked.filter { case (fw, role) => fw.nonEmpty && role.nonEmpty }
  }

  private def inScope(rows: List[RoleAssignment], requested: Option[String]): List[RoleAssignment] =
    requested.map(f => rows.filter(_.frameworkId == f)).getOrElse(rows)

  private def roleOf(r: RoleAssignment): Option[(String, String)] = r.currentRole.map(r.frameworkId -> _)

  private def targetsOf(rows: List[RoleAssignment]): List[(String, String)] =
    rows.flatMap(r => r.targetRoles.toList.sorted.map(r.frameworkId -> _))
}
