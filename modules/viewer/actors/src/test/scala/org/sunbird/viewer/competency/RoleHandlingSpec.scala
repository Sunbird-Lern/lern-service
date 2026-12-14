package org.sunbird.viewer.competency

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.keys.JsonKey
import org.sunbird.response.Response

import scala.collection.JavaConverters._
import scala.collection.mutable

/**
 * Role handling end to end through CompetencyService and the real CompetencyDao, over an
 * in-memory stand-in for Cassandra and a canned framework read.
 */
class RoleHandlingSpec extends AnyFlatSpec with Matchers {

  private val fw = "fw_health_competency"
  private val learner = "user-1"

  // Three tiers; leaves a, b, c, d.
  private val framework =
    """{"result":{"framework":{"identifier":"fw_health_competency","objectType":"CompetencyFramework",
       "categories":[{"code":"competency","terms":[
         {"code":"area","children":[
           {"code":"comp-1","children":[{"code":"a"},{"code":"b"}]},
           {"code":"comp-2","children":[{"code":"c"},{"code":"d"}]}]}]}]}}}"""

  /** Primary key columns per table, so an insert overwrites the row Cassandra would. */
  private val keys = Map(
    "role_skill" -> List("framework_id", "roleid"),
    "user_role" -> List("userid", "framework_id"),
    "user_skill_evidence" -> List("userid", "skillid", "evidenceid"),
    "user_role_history" -> List("userid", "changeid"))

  /**
   * Just enough of CassandraOperation for the role and profile tables.
   *
   * An insert merges into the existing row, as a CQL INSERT does: columns it does not name keep
   * their value. A batch applies all of its rows or none of them.
   */
  private class InMemoryCassandra extends InvocationHandler {
    val tables = mutable.Map[String, mutable.LinkedHashMap[List[AnyRef], util.Map[String, AnyRef]]]()

    private var failAtRow = 0
    private var rowsWritten = 0

    /** The Nth row written from now on fails, together with the rest of its statement. */
    def failNthRow(n: Int): Unit = failAtRow = rowsWritten + n

    private def table(name: String) = tables.getOrElseUpdate(name, mutable.LinkedHashMap())

    private def matches(row: util.Map[String, AnyRef], filter: util.Map[String, _]): Boolean =
      filter.asScala.forall { case (k, v) => row.get(k) == v }

    /** Counts `n` rows against the injected failure, before any of them is applied. */
    private def write(n: Int): Unit = {
      if (failAtRow > 0 && rowsWritten < failAtRow && rowsWritten + n >= failAtRow) {
        failAtRow = 0
        throw new RuntimeException("injected write timeout")
      }
      rowsWritten += n
    }

    private def insert(tableName: String, values: util.Map[String, AnyRef]): Unit = {
      val t = table(tableName)
      val key = keys(tableName).map(values.get)
      t.getOrElseUpdate(key, new util.HashMap[String, AnyRef]()).putAll(values)
    }

    private def delete(tableName: String, key: util.Map[String, _]): Unit = {
      val t = table(tableName)
      t.filter { case (_, row) => matches(row, key) }.keys.toList.foreach(t.remove)
    }

    override def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef = m.getName match {
      case "insertRecord" if args.length == 4 =>
        write(1)
        insert(args(1).toString, args(2).asInstanceOf[util.Map[String, AnyRef]])
        new Response()
      case "batchInsertLogged" =>
        val rows = args(2).asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala
        write(rows.size)
        rows.foreach(insert(args(1).toString, _))
        new Response()
      case "getRecords" if args.length == 5 =>
        val filter = args(2).asInstanceOf[util.Map[String, AnyRef]]
        val found = table(args(1).toString).values.filter(matches(_, filter)).toList
        val r = new Response()
        r.put(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]](found.asJava))
        r
      case "deleteRecord" if args.length == 4 && args(2).isInstanceOf[util.Map[_, _]] =>
        write(1)
        delete(args(1).toString, args(2).asInstanceOf[util.Map[String, String]])
        null
      case "batchDelete" =>
        val ks = args(2).asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala
        write(ks.size)
        ks.foreach(delete(args(1).toString, _))
        new Response()
      case other => throw new UnsupportedOperationException(s"not faked: $other")
    }
  }

  private def newService(store: InMemoryCassandra = new InMemoryCassandra): (CompetencyService, InMemoryCassandra) = {
    CompetencyFrameworkUtil.invalidate("") // the cache is JVM-wide; start each test cold
    val ops = Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[CassandraOperation]), store)
      .asInstanceOf[CassandraOperation]
    val service = new CompetencyService(ops, "sunbird_courses") {
      override protected def newFrameworkUtil(dao: CompetencyDao): CompetencyFrameworkUtil =
        new CompetencyFrameworkUtil(dao.readRoleSkills) {
          override protected def fetchFramework(frameworkId: String): String = framework
        }
    }
    (service, store)
  }

  private def role(id: String, skills: String*) = RoleDefinition(id, id, skills.toSet)

  /** (skills required, readiness) for one role, or None when the role cannot be measured. */
  private def measured(s: CompetencyService, roleId: String): Option[(Int, Int)] =
    s.gap(learner, fw, roleId, null).map { case (rows, readiness) => (rows.size, readiness) }

  // ---- D1: readiness must not fail open ---------------------------------------------------------

  "gap" should "still measure a learner against their assigned role after it is retired" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    measured(s, "staff-nurse-icu") shouldBe Some((2, 0))
  }

  it should "not report an unknown role as 100% ready" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    measured(s, "no-such-role") shouldBe None
  }

  it should "still measure a live role normally" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    measured(s, "staff-nurse-icu") shouldBe Some((2, 0))
  }

  // ---- D3: a role edit is visible on every instance at once -------------------------------------

  // The framework cache is per JVM. Another pod's role write reaches the shared database but not
  // this JVM's cache, so it is modelled as rows written straight into the store, with no
  // invalidation here.
  private def writtenByAnotherPod(store: InMemoryCassandra, roleId: String, skills: String*): Unit = {
    val t = store.tables.getOrElseUpdate("role_skill", mutable.LinkedHashMap())
    val row = new util.HashMap[String, AnyRef]()
    row.put("framework_id", fw); row.put("roleid", roleId); row.put("skills", skills.toSet.asJava)
    row.put("role_name", roleId); row.put("status", RoleStatus.LIVE); row.put("version", Integer.valueOf(1))
    t.put(List(fw, roleId), row)
  }

  "a role authored on another pod" should "be measured here straight away" in {
    val (s, store) = newService()
    s.meta(fw, null) // this pod's cache is warm before the role exists

    writtenByAnotherPod(store, "staff-nurse-icu", "a", "b")

    measured(s, "staff-nurse-icu") shouldBe Some((2, 0))
  }

  it should "show a requirement change made on another pod straight away" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    measured(s, "staff-nurse-icu") shouldBe Some((2, 0)) // this pod caches the two-skill version

    writtenByAnotherPod(store, "staff-nurse-icu", "a", "b", "c")

    measured(s, "staff-nurse-icu") shouldBe Some((3, 0))
  }

  // ---- D2: role assignments must name a live role -----------------------------------------------

  "updateRole" should "reject a target role that does not exist" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    an[IllegalArgumentException] should be thrownBy
      s.updateRole(RoleAssignment(learner, fw, None, Set("foo"), RoleSource.SELF, 0L), null)
    store.tables.get("user_role").forall(_.isEmpty) shouldBe true
  }

  it should "reject a current role that does not exist" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    an[IllegalArgumentException] should be thrownBy
      s.updateRole(RoleAssignment(learner, fw, Some("bar"), Set.empty, RoleSource.HRMS, 0L), null)
  }

  it should "reject a newly chosen target role that is retired" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    an[IllegalArgumentException] should be thrownBy
      s.updateRole(RoleAssignment(learner, fw, None, Set("staff-nurse-icu"), RoleSource.SELF, 0L), null)
  }

  it should "keep a retired role the learner already holds when only the targets change" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleUpsert(fw, role("nursing-officer", "c"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    s.updateRole(RoleAssignment(learner, fw, Some("staff-nurse-icu"), Set("nursing-officer"),
      RoleSource.SELF, 0L), null)
    s.role(learner, null).map(a => (a.currentRole, a.targetRoles)) shouldBe
      Some((Some("staff-nurse-icu"), Set("nursing-officer")))
  }

  it should "accept live roles" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleUpsert(fw, role("nursing-officer", "c"), null)

    s.updateRole(RoleAssignment(learner, fw, Some("staff-nurse-icu"), Set("nursing-officer"),
      RoleSource.HRMS, 0L), null)
    s.role(learner, null).flatMap(_.currentRole) shouldBe Some("staff-nurse-icu")
  }

  // ---- D4: an upsert must never delete a role ---------------------------------------------------

  "roleUpsert" should "reject an empty skill set and leave the role intact" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    an[IllegalArgumentException] should be thrownBy s.roleUpsert(fw, role("staff-nurse-icu"), null)
    s.roleRead(fw, Some("staff-nurse-icu"), null).map(_.skills) shouldBe List(Set("a", "b"))
  }

  it should "reject a skill set with no valid leaf and leave the role intact" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    an[IllegalArgumentException] should be thrownBy
      s.roleUpsert(fw, role("staff-nurse-icu", "comp-1", "typo"), null)
    s.roleRead(fw, Some("staff-nurse-icu"), null).map(_.skills) shouldBe List(Set("a", "b"))
  }

  "roleImport" should "write nothing when any role in the matrix has no valid skill" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)

    an[IllegalArgumentException] should be thrownBy
      s.roleImport(fw, List(role("nursing-officer", "c"), role("staff-nurse-icu")), dryRun = false, null)
    s.roleRead(fw, None, null).map(r => r.roleId -> r.skills) shouldBe
      List("staff-nurse-icu" -> Set("a", "b"))
  }

  // A dry run is how an admin checks a matrix before applying it; passing what the real run then
  // refuses would defeat it.
  it should "refuse in a dry run exactly what the real run refuses" in {
    val (s, _) = newService()
    an[IllegalArgumentException] should be thrownBy
      s.roleImport(fw, List(role("nursing-officer", "comp-1", "typo")), dryRun = true, null)
    s.roleImport(fw, List(role("nursing-officer", "c", "typo")), dryRun = true, null)
      .map(d => (d.roleId, d.added.toSet, d.rejected.toSet)) shouldBe List(("nursing-officer", Set("c"), Set("typo")))
  }

  // ---- D6: a role write that fails part-way must not leave the role half changed ----------------

  "role_skill" should "hold one row per role, with its skills as a set" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleUpsert(fw, role("nursing-officer", "c"), null)

    store.tables("role_skill").keySet shouldBe Set(List(fw, "staff-nurse-icu"), List(fw, "nursing-officer"))
    store.tables("role_skill")(List(fw, "staff-nurse-icu")).get("skills")
      .asInstanceOf[util.Collection[String]].asScala.toSet shouldBe Set("a", "b")
  }

  "roleRetire" should "leave the role live when the write fails" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b", "c"), null)
    store.failNthRow(1)

    an[Exception] should be thrownBy s.roleRetire(fw, "staff-nurse-icu", null)
    s.roleRead(fw, Some("staff-nurse-icu"), null).map(_.status) shouldBe List(RoleStatus.LIVE)
  }

  "roleUpsert" should "keep the old skills whole when the write fails" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    store.failNthRow(1)

    an[Exception] should be thrownBy s.roleUpsert(fw, role("staff-nurse-icu", "c", "d"), null)
    s.roleRead(fw, Some("staff-nurse-icu"), null).map(_.skills) shouldBe List(Set("a", "b"))
  }

  // ---- D7: a retired role stays retired; targets can be cleared ---------------------------------

  private def statusOf(s: CompetencyService, roleId: String): String =
    s.roleRead(fw, Some(roleId), null).map(_.status).head

  it should "keep a retired role retired when its requirements are edited" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    s.roleUpsert(fw, role("staff-nurse-icu", "a", "c"), null)
    statusOf(s, "staff-nurse-icu") shouldBe RoleStatus.RETIRED
  }

  it should "bring a retired role back only when asked to reactivate it" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null, reactivate = true)
    statusOf(s, "staff-nurse-icu") shouldBe RoleStatus.LIVE
  }

  it should "report a reactivation as a change, and a plain re-upsert of a live role as none" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    val back = s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null, reactivate = true)
    (back.reactivated, back.changed) shouldBe (true, true)
    val again = s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null, reactivate = true)
    (again.reactivated, again.changed) shouldBe (false, false)
  }

  "roleImport" should "not bring back a retired role named in an old matrix" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.roleRetire(fw, "staff-nurse-icu", null)

    s.roleImport(fw, List(role("staff-nurse-icu", "a", "b"), role("nursing-officer", "c")),
      dryRun = false, null)
    statusOf(s, "staff-nurse-icu") shouldBe RoleStatus.RETIRED
    statusOf(s, "nursing-officer") shouldBe RoleStatus.LIVE
  }

  "updateRole" should "clear the target roles when given an empty set, removing a row left empty" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    s.updateRole(RoleAssignment(learner, fw, None, Set("staff-nurse-icu"), RoleSource.SELF, 0L), null)

    s.updateRole(RoleAssignment(learner, fw, None, Set.empty, RoleSource.SELF, 0L), null)
    s.role(learner, null) shouldBe None
    store.tables("user_role") shouldBe empty
  }

  // ---- role assignment history ------------------------------------------------------------------

  "role history" should "record every assignment change, newest first, with who made it" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.roleUpsert(fw, role("charge-nurse", "b"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null, changedBy = Some("admin-1"))
    s.updateRole(RoleAssignment(learner, fw, Some("staff-nurse-icu"), Set("charge-nurse"), RoleSource.SELF, 0L),
      null, changedBy = Some(learner))

    val h = s.roleAssignmentHistory(learner, null)
    // the row holding the current role keeps its HRMS source; changedBy tells the learner's edit apart
    h.map(_.source) shouldBe List(RoleSource.HRMS, RoleSource.HRMS)
    h.map(_.changedBy) shouldBe List(Some(learner), Some("admin-1"))
    h.head.targetRoles shouldBe Set("charge-nurse")
    h.last.assignedRole shouldBe Some("staff-nurse-icu")
  }

  it should "not record an assignment that changes nothing" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    s.roleAssignmentHistory(learner, null) should have size 1
  }

  it should "not fail the assignment when the history write fails" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    store.failNthRow(2) // row 1: user_role; row 2: its history row
    noException should be thrownBy s.assignRole(learner, fw, "staff-nurse-icu", null)

    s.role(learner, null).flatMap(_.currentRole) shouldBe Some("staff-nurse-icu")
    s.roleAssignmentHistory(learner, null) shouldBe empty
  }

  // ---- role_skill dates -------------------------------------------------------------------------

  private def updatedOn(store: InMemoryCassandra): AnyRef =
    store.tables("role_skill")(List(fw, "staff-nurse-icu")).get("updated_on")

  private def setUpdatedOn(store: InMemoryCassandra, d: util.Date): Unit =
    store.tables("role_skill")(List(fw, "staff-nurse-icu")).put("updated_on", d)

  "roleUpsert" should "move updated_on when the role changes, and keep it when nothing changes" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    val old = new util.Date(1000L)
    setUpdatedOn(store, old)

    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    updatedOn(store) shouldBe old

    s.roleUpsert(fw, role("staff-nurse-icu", "a", "b"), null)
    updatedOn(store) should not be old
    s.roleRead(fw, Some("staff-nurse-icu"), null).head.updatedOn shouldBe updatedOn(store).asInstanceOf[util.Date].getTime
  }

  "roleRetire" should "move updated_on once, not on a repeat retire" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    val old = new util.Date(1000L)
    setUpdatedOn(store, old)

    s.roleRetire(fw, "staff-nurse-icu", null)
    updatedOn(store) should not be old

    setUpdatedOn(store, old)
    s.roleRetire(fw, "staff-nurse-icu", null)
    updatedOn(store) shouldBe old
  }

  // ---- one current role, target roles from any framework ----------------------------------------

  private val fw2 = "fw_other"

  private def rowsOf(store: InMemoryCassandra): Map[AnyRef, util.Map[String, AnyRef]] =
    store.tables.get("user_role").map(_.values.map(r => r.get("framework_id") -> r).toMap).getOrElse(Map.empty)

  "user_role" should "keep target roles in two frameworks independently" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.roleUpsert(fw2, role("charge-nurse", "c"), null)
    s.updateTargets(learner, fw, Set("staff-nurse-icu"), None, null)
    s.updateTargets(learner, fw2, Set("charge-nurse"), None, null)

    s.roles(learner, null).map(r => r.frameworkId -> r.targetRoles).toMap shouldBe
      Map(fw -> Set("staff-nurse-icu"), fw2 -> Set("charge-nurse"))
  }

  it should "move the single current role to another framework and keep the old framework's targets" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.roleUpsert(fw, role("nursing-officer", "b"), null)
    s.roleUpsert(fw2, role("charge-nurse", "c"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    s.updateTargets(learner, fw, Set("nursing-officer"), None, null)

    s.assignRole(learner, fw2, "charge-nurse", null, changedBy = Some("admin-1"))

    s.roles(learner, null).filter(_.currentRole.isDefined).map(r => r.frameworkId -> r.currentRole) shouldBe
      List(fw2 -> Some("charge-nurse"))
    rowsOf(store)(fw).get("assigned_on") shouldBe (null: AnyRef)
    s.roles(learner, null).find(_.frameworkId == fw).map(_.targetRoles) shouldBe Some(Set("nursing-officer"))
    s.roleAssignmentHistory(learner, null).take(2).map(h => h.frameworkId -> h.assignedRole).toSet shouldBe
      Set(fw2 -> Some("charge-nurse"), fw -> None)
  }

  it should "remove the old framework's row when the current role leaves it with no targets" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.roleUpsert(fw2, role("charge-nurse", "c"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)

    s.assignRole(learner, fw2, "charge-nurse", null)
    rowsOf(store).keySet shouldBe Set(fw2)
  }

  it should "never touch the current role when the learner changes targets" in {
    val (s, _) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.roleUpsert(fw2, role("charge-nurse", "c"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)

    s.updateTargets(learner, fw2, Set("charge-nurse"), Some(learner), null)
    s.updateTargets(learner, fw, Set.empty, Some(learner), null)

    val current = s.roles(learner, null).filter(_.currentRole.isDefined)
    current.map(r => (r.frameworkId, r.currentRole, r.source)) shouldBe
      List((fw, Some("staff-nurse-icu"), RoleSource.HRMS))
  }

  it should "leave the current role where it was when the move fails" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.roleUpsert(fw2, role("charge-nurse", "c"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    store.failNthRow(1) // the move is one batch of two rows

    an[Exception] should be thrownBy s.assignRole(learner, fw2, "charge-nurse", null)
    s.roles(learner, null).map(r => r.frameworkId -> r.currentRole) shouldBe List(fw -> Some("staff-nurse-icu"))
  }

  it should "not rewrite an unchanged current role" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    val assignedOn = rowsOf(store)(fw).get("assigned_on")

    s.assignRole(learner, fw, "staff-nurse-icu", null)
    rowsOf(store)(fw).get("assigned_on") shouldBe assignedOn
  }

  it should "treat a row with no current role and no targets as absent" in {
    val (s, store) = newService()
    s.roleUpsert(fw, role("staff-nurse-icu", "a"), null)
    s.assignRole(learner, fw, "staff-nurse-icu", null)
    val empty = new util.HashMap[String, AnyRef]()
    empty.put("userid", learner); empty.put("framework_id", fw2); empty.put("source", RoleSource.SELF)
    store.tables("user_role").put(List(learner, fw2), empty)

    s.roles(learner, null).map(_.frameworkId) shouldBe List(fw)
  }
}
