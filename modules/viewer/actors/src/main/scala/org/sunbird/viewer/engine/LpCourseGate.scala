package org.sunbird.viewer.engine

import java.util

import org.apache.commons.lang3.StringUtils
import org.sunbird.activity.util.HierarchyRelationsUtil
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.keys.JsonKey
import org.sunbird.learner.util.Util
import org.sunbird.request.RequestContext

import scala.collection.JavaConverters._

// An LP opens a course by enrolling the learner into its course batch; content in a course not opened yet is locked.
class LpCourseGate(relations: HierarchyRelationsUtil,
                   enrolled: (String, String, String, RequestContext) => Boolean,
                   batchExists: (String, String, RequestContext) => Boolean) {

  /** The LP course a content belongs to, when the learner may not consume it yet. */
  def lockedCourse(userId: String, collectionId: String, contextId: String, contentId: String,
                   ctx: RequestContext): Option[String] = {
    if (Seq(userId, collectionId, contextId, contentId).exists(StringUtils.isBlank)) return None
    val trackable = relations.getTrackableNodes(collectionId, ctx).toSet
    if (trackable.isEmpty) return None
    // ancestors are nearest first, so this is the course that holds the content
    relations.getAncestors(collectionId, contentId, ctx).find(trackable.contains).filter { course =>
      val courseBatch = contextId + ":" + course
      // an LP batch created without its course batches can never open them, so its learners are not locked out
      !enrolled(userId, course, courseBatch, ctx) && batchExists(course, courseBatch, ctx)
    }
  }
}

object LpCourseGate {

  val Open: LpCourseGate = new LpCourseGate(null, (_, _, _, _) => true, (_, _, _) => false) {
    override def lockedCourse(userId: String, collectionId: String, contextId: String, contentId: String,
                              ctx: RequestContext): Option[String] = None
  }

  private def rows(ops: CassandraOperation, keyspace: String, table: String, key: Map[String, AnyRef],
                   fields: List[String], ctx: RequestContext): List[util.Map[String, AnyRef]] =
    ops.getRecordByIdentifier(keyspace, table, new util.HashMap[String, AnyRef](key.asJava), fields.asJava, ctx)
      .getResult.getOrDefault(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]]())
      .asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala.toList

  def apply(ops: CassandraOperation): LpCourseGate = {
    val enrolments = Util.dbInfoMap.get(JsonKey.LEARNER_COURSE_DB)
    val batches = Util.dbInfoMap.get(JsonKey.COURSE_BATCH_DB)
    new LpCourseGate(HierarchyRelationsUtil(ops),
      (userId, course, batch, ctx) =>
        rows(ops, enrolments.getKeySpace, enrolments.getTableName,
          Map("userid" -> userId, "courseid" -> course, "batchid" -> batch), List("active"), ctx)
          .exists(r => !java.lang.Boolean.FALSE.equals(r.get("active"))),
      (course, batch, ctx) =>
        rows(ops, batches.getKeySpace, batches.getTableName,
          Map("courseid" -> course, "batchid" -> batch), List("batchid"), ctx).nonEmpty)
  }
}
