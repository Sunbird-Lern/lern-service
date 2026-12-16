package org.sunbird.viewer.actor

import com.google.gson.Gson
import org.apache.commons.collections4.CollectionUtils
import org.sunbird.activity.domain.{ActorObject, ContentStatus, EventContext, EventData, EventObject, TelemetryEvent, UserContentConsumption, UserEnrolmentAgg}
import org.sunbird.activity.util.{ActivityAggregateUtil, CertificateUtil, HierarchyRelationsUtil}
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.common.ProjectUtil
import org.sunbird.exception.ProjectCommonException
import org.sunbird.response.ResponseCode
import org.sunbird.enrolments.BaseEnrolmentActor
import org.sunbird.helper.ServiceFactory
import org.sunbird.kafka.KafkaClient
import org.sunbird.keys.JsonKey
import org.sunbird.learner.util.Util
import org.sunbird.request.{Request, RequestContext}
import org.sunbird.viewer.util.EnrolmentGuard

import java.util
import scala.collection.JavaConverters._

// Recursive rollup (reuses ActivityAggregateUtil); optionality is per-user (user_enrolments.optional_nodes), recomputed from DB each call -> idempotent.
class ViewerAggregatorActor extends BaseEnrolmentActor {

  private var cassandraOperation: CassandraOperation = ServiceFactory.getInstance
  private var hierarchyRelationsUtil: HierarchyRelationsUtil = HierarchyRelationsUtil(cassandraOperation)
  private var carryForwardService: CarryForwardService = new CarryForwardService(cassandraOperation)
  private val activityAggUtil = new ActivityAggregateUtil()
  private var certificateUtil: CertificateUtil = CertificateUtil()
  private val gson = new Gson()
  private def auditEventTopic = Option(ProjectUtil.getConfigValue("kafka_topics_audit_event")).getOrElse("dev.telemetry.raw")

  private val enrolmentDBInfo = Util.dbInfoMap.get(JsonKey.LEARNER_COURSE_DB)
  private val activityAggDBInfo = Util.dbInfoMap.get(JsonKey.GROUP_ACTIVITY_DB)
  private val consumptionDBInfo = Util.dbInfoMap.get(JsonKey.LEARNER_CONTENT_DB)
  private val courseBatchDBInfo = Util.dbInfoMap.get(JsonKey.COURSE_BATCH_DB)
  private val CONSUMPTION_TABLE = "user_content_consumption"

  private lazy val lpProgression = new org.sunbird.viewer.engine.LpProgression(
    context, cassandraOperation, hierarchyRelationsUtil, certificateUtil,
    enrolmentDBInfo.getKeySpace, enrolmentDBInfo.getTableName,
    courseBatchDBInfo.getKeySpace, courseBatchDBInfo.getTableName,
    reAggregate _)

  private def reAggregate(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit = {
    val req = new Request(); req.setRequestContext(ctx); req.setOperation("aggregate")
    req.put(JsonKey.USER_ID, userId); req.put("courseId", courseId); req.put("batchId", batchId)
    self.tell(req, org.apache.pekko.actor.ActorRef.noSender)
  }

  override def onReceive(request: Request): Unit = {
    request.getOperation match {
      case "aggregate" =>
        try {
          aggregate(request)
          sender().tell(successResponse(), self)
        } catch {
          case ex: Exception =>
            logger.error(request.getRequestContext, s"ViewerAggregatorActor.aggregate failed: ${ex.getMessage}", ex)
            ProjectCommonException.throwServerErrorException(ResponseCode.SERVER_ERROR, ex.getMessage)
        }
      case "enrolHook" =>
        try { enrolHook(request); sender().tell(successResponse(), self) }
        catch { case ex: Exception => logger.error(request.getRequestContext, s"ViewerAggregatorActor.enrolHook failed: ${ex.getMessage}", ex); sender().tell(successResponse(), self) }
      case _           => onReceiveUnsupportedOperation(request.getOperation)
    }
  }

  private def aggregate(request: Request): Unit = {
    val ctx = request.getRequestContext
    val userId = request.get(JsonKey.USER_ID).asInstanceOf[String]
    // accept courseId (else legacy courseId) / batchId (else legacy batchId)
    val courseId = ViewerRequestKeys.courseId(request).orNull
    val batchId = ViewerRequestKeys.batchId(request).orNull
    val contentId = Option(request.get("contentId")).map(_.toString).filter(_.nonEmpty).orNull
    if (userId == null || courseId == null) {
      logger.warn(ctx, s"ViewerAggregatorActor: missing userId/courseId, skipping", null)
      return
    }

    logger.info(ctx, s"viewer.rollup: start | user=$userId course=$courseId batch=$batchId mode=${ViewerMode.mode()}")

    ViewerMode.mode() match {
      // NoContext: the trigger key is collapsed (content/collection), so fan out to the user's REAL enrolments.
      case "noContext" => aggregateNoContext(userId, courseId, contentId, ViewerMode.scope(), ctx)
      // Copy: roll up the triggering enrolment, then carry the leaf into other active enrolments that contain it.
      case "copy"      => aggregateCopy(userId, courseId, batchId, contentId, ViewerMode.scope(), ctx)
      // strict: consumption lives at (collection, batch); recompute the triggering enrolment tree (today's path).
      case _           => recomputeStrict(userId, courseId, batchId, ctx)
    }
  }

  // strict / copy in-context recompute: consumption at (collection, batch) -> rollup the triggering enrolment tree.
  private def recomputeStrict(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit = {
    val rows = readConsumption(userId, courseId, batchId, ctx)
    if (CollectionUtils.isEmpty(rows)) {
      logger.info(ctx, s"viewer.rollup: no-consumption | user=$userId course=$courseId")
      lpProgression.onAggregated(userId, courseId, batchId, Set.empty, ctx)
      return
    }
    val contentStatusMap: Map[String, ContentStatus] = activityAggUtil.getContentStatusFromContents(rows)
    rollupFromStatusMap(userId, courseId, batchId, contentStatusMap, storeContentStatus = true, ctx)
  }

  // Copy: recompute the triggering enrolment, then reverse fan-out - carry the just-consumed leaf into the user's other
  // active enrolments whose hierarchy contains it (rule-gated), and recompute each. Guard skips already-complete enrolments.
  private def aggregateCopy(userId: String, courseId: String, batchId: String, contentId: String, scope: String, ctx: RequestContext): Unit = {
    recomputeStrict(userId, courseId, batchId, ctx)
    if (contentId != null) {
      activeTopLevelEnrolments(userId, ctx).foreach { case (course, batch, status) =>
        if (status != 2 && !(course == courseId && batch == batchId) &&
            hierarchyRelationsUtil.getLeafNodes(course, course, ctx).contains(contentId))
          carryAndRecompute(userId, course, batch, scope, ctx)
      }
    }
  }

  // carry the user's qualifying prior completions into (course, batch), then recompute (copied rows are now at the strict key).
  private def carryAndRecompute(userId: String, courseId: String, batchId: String, scope: String, ctx: RequestContext): Unit = {
    val leaves = hierarchyRelationsUtil.getLeafNodes(courseId, courseId, ctx)
    if (leaves.isEmpty) return
    val target = targetOf(courseId, batchId, ctx) // the target (course, batch)'s own window -> withinContextDuration
    carryForwardService.carryForward(userId, courseId, batchId, leaves, scope, target, System.currentTimeMillis(), ctx)
    recomputeStrict(userId, courseId, batchId, ctx)
  }

  // carry-forward window = the target (course, batch)'s own start/end from course_batch (fail-safe None -> withinContextDuration abstains).
  private def targetOf(courseId: String, batchId: String, ctx: RequestContext): CarryForwardRules.Target =
    try {
      val keyspace = Option(ProjectUtil.getConfigValue("sunbird_course_keyspace")).getOrElse("sunbird_courses")
      val filters = new util.HashMap[String, AnyRef]() {{ put("courseid", courseId); put("batchid", batchId) }}
      val rows = cassandraOperation.getRecords(keyspace, "course_batch", filters.asInstanceOf[util.Map[String, AnyRef]], null, ctx)
        .getResult.getOrDefault(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]])
        .asInstanceOf[util.List[util.Map[String, AnyRef]]]
      if (rows.isEmpty) CarryForwardRules.Target(None, None, None)
      else {
        val r = rows.get(0)
        val start = millisOf(r, "start_date", "startDate")     // batch schedule window
        val end = millisOf(r, "end_date", "endDate")           // absent for an open-ended batch -> rule checks only "after start"
        CarryForwardRules.Target(start, end, None)
      }
    } catch { case _: Throwable => CarryForwardRules.Target(None, None, None) }

  // first non-null of the given columns, as epoch millis; tolerates Date, Number, epoch-string, or "yyyy-MM-dd[ HH:mm:ss]"
  private def millisOf(r: util.Map[String, AnyRef], keys: String*): Option[Long] =
    keys.iterator.map(r.get).find(_ != null).flatMap {
      case d: java.util.Date => Some(d.getTime)
      case n: Number         => Some(n.longValue())
      case s: String if s.nonEmpty => parseMillis(s)
      case _                 => None
    }

  // course_batch timestamps come back as Date (handled above); this is a fail-safe for a string form like "2026-07-14 18:30:00.000000+0000"
  private def parseMillis(s: String): Option[Long] = {
    try return Some(s.toLong) catch { case _: Throwable => }
    List("yyyy-MM-dd HH:mm:ss.SSSSSSZ", "yyyy-MM-dd HH:mm:ss.SSSZ", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd").foreach { f =>
      try {
        val fmt = new java.text.SimpleDateFormat(f); fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"))
        return Some(fmt.parse(s).getTime)
      } catch { case _: Throwable => }
    }
    None
  }

  // Enrol hook (called after upsertEnrollment): copy carries prior completions; noContext recomputes from existing rows; strict is a no-op.
  private def enrolHook(request: Request): Unit = {
    val ctx = request.getRequestContext
    val userId = request.get(JsonKey.USER_ID).asInstanceOf[String]
    val courseId = ViewerRequestKeys.courseId(request).orNull
    val batchId = ViewerRequestKeys.batchId(request).orNull
    if (userId == null || courseId == null) return
    ViewerMode.mode() match {
      case "copy"      => carryAndRecompute(userId, courseId, batchId, ViewerMode.scope(), ctx)
      case "noContext" => recomputeNoContext(userId, courseId, batchId, ViewerMode.scope(), ctx)
      case _           => // strict: no-op
    }
  }

  // The recursive rollup given a (userId, courseId, batchId) enrolment tree and an already-computed leaf-status map.
  // storeContentStatus=false (NoContext Content) skips writing the contentstatus column - status is resolve-on-read.
  private def rollupFromStatusMap(userId: String, courseId: String, batchId: String,
                                  contentStatusMap: Map[String, ContentStatus], storeContentStatus: Boolean,
                                  ctx: RequestContext): Unit = {
    val uc = UserContentConsumption(userId, batchId, courseId, contentStatusMap)

    // Root leaves + the tree's nodes (via ancestors) — needed before computing effectiveOptional.
    val leafNodes = hierarchyRelationsUtil.getLeafNodes(courseId, courseId, ctx)
    if (leafNodes.isEmpty) {
      logger.warn(ctx, s"ViewerAggregatorActor: no leafNodes for courseId=$courseId; is hierarchy_relations published?", null)
      return
    }

    // The user's enrolment partition, read once: the root row's optional_nodes here, every tree row in writeAllNodeEnrolments.
    val enrolRows = readEnrolments(userId, ctx)
    // Per-learner optional COURSES from user_enrolments.optional_nodes (LP policy; course-level).
    val perLearnerOptionalCourses: List[String] = optionalNodesOf(enrolRows, courseId, batchId)
    val ancestors: Map[String, List[String]] = uc.contents.map { case (contentId, content) =>
      (contentId, hierarchyRelationsUtil.getAncestors(courseId, content.contentId, ctx))
    }.toMap
    val childCollections = ancestors.values.flatten.filter(_ != courseId).toList.distinct

    // effectiveOptional leaves = author-marked hierarchy optionalnodes ∪ leaves of per-learner optional courses
    val treeNodes = courseId :: childCollections
    val hierarchyOptionalLeaves = treeNodes.flatMap(n => hierarchyRelationsUtil.getOptionalNodes(courseId, n, ctx)).distinct
    val optionalCourseLeaves = perLearnerOptionalCourses.flatMap(c => hierarchyRelationsUtil.getLeafNodes(courseId, c, ctx)).distinct
    val effectiveOptional: List[String] = (hierarchyOptionalLeaves ++ optionalCourseLeaves).distinct

    // per-node batch context: the LP root + its levels keep the LP batch (cb:B); a course — and any
    // unit/module under it — use that course's child batch (cb:B:course).
    val trackableSet: Set[String] = hierarchyRelationsUtil.getTrackableNodes(courseId, ctx).toSet
    // an LP's child rows belong to its root enrolment; without one, a rollup would only overwrite rows nobody enrolled in
    if (trackableSet.nonEmpty && !enrolRows.exists(r => r.get("courseId") == courseId && r.get("batchId") == batchId && r.get("active") != null)) {
      logger.info(ctx, s"viewer.rollup: skip(not enrolled in the LP batch) | user=$userId course=$courseId batch=$batchId")
      return
    }
    def ownerCourseOf(node: String): Option[String] =
      if (trackableSet.contains(node)) Some(node)
      else ancestors.values.collectFirst {
        case anc if anc.contains(node) => anc.dropWhile(_ != node).drop(1).find(trackableSet.contains)
      }.flatten
    val contextOf: String => String = node =>
      if (node == courseId) "cb:" + batchId
      else ownerCourseOf(node).map(c => "cb:" + batchId + ":" + c).getOrElse("cb:" + batchId)

    // Aggregates: root + every ancestor node; required per node = its leafNodes − effectiveOptional.
    val courseAgg = activityAggUtil.computeCourseActivityAgg(uc, leafNodes, effectiveOptional, contextOf, ctx)
    val collectionsAllLeafNodes: Map[String, List[String]] = childCollections.map { col =>
      (col, hierarchyRelationsUtil.getLeafNodes(courseId, col, ctx))
    }.toMap
    val collectionsWithLeafNodes: Map[String, List[String]] =
      collectionsAllLeafNodes.map { case (col, leaves) => col -> leaves.diff(effectiveOptional) }
    val moduleAggs = activityAggUtil.computeModuleActivityAgg(uc, courseId, ancestors, collectionsWithLeafNodes, contextOf, ctx)

    val allAggs: List[UserEnrolmentAgg] = courseAgg.toList ++ moduleAggs

    // Write user_activity_agg (frozen content_status + agg) for root + every node
    writeActivityAggregates(allAggs, ctx)
    logger.info(ctx, s"viewer.rollup: nodes rolled-up n=${allAggs.size} | user=$userId course=$courseId batch=$batchId")

    // Per-node progress: nodeId -> (completedCount, requiredLeaves) for root + every trackable ancestor.
    val nodeProgress = scala.collection.mutable.LinkedHashMap[String, (Int, List[String])]()
    courseAgg.foreach(a => nodeProgress(courseId) = (completedCountOf(a), leafNodes.diff(effectiveOptional)))
    moduleAggs.foreach(a => nodeProgress(a.activityAgg.activity_id) =
      (completedCountOf(a), collectionsWithLeafNodes.getOrElse(a.activityAgg.activity_id, Nil)))
    // contentStatus records every leaf the learner completed, optional ones included; only progress excludes them
    val allLeavesOf: Map[String, List[String]] = collectionsAllLeafNodes + (courseId -> leafNodes)

    // An LP root's progress/status is owned by LpProgressionEngine (course counts), not by the
    // leaf rollup. Writing both here and there let the leaf write consume the 0->2 transition that
    // guards the LP certificate, so the rollup only maintains contentStatus on an LP root.
    val isLpRoot = trackableSet.nonEmpty
    // Update user_enrolments status for every enrolled node in this tree (keyed off existing rows; root included)
    val completedNow = writeAllNodeEnrolments(userId, courseId, batchId, enrolRows, nodeProgress.toMap, allLeavesOf,
      contentStatusMap, storeContentStatus, isLpRoot, ctx)

    lpProgression.onAggregated(userId, courseId, batchId, completedNow, ctx)
  }

  // NoContext: the write key is collapsed, so find the user's real active enrolments the completion affects and recompute each.
  private def aggregateNoContext(userId: String, collapsedCourse: String, contentId: String, scope: String, ctx: RequestContext): Unit = {
    val enrolments = activeTopLevelEnrolments(userId, ctx)
    val targets = scope match {
      // collection: the collapsed course IS the collection -> recompute each of the user's active batches of it
      case "collection" => enrolments.filter { case (course, _, _) => course == collapsedCourse }
      // content: the collapsed course IS the leaf -> recompute each active course whose hierarchy contains it
      case _ =>
        if (contentId == null) Nil
        else enrolments.filter { case (course, _, _) => hierarchyRelationsUtil.getLeafNodes(course, course, ctx).contains(contentId) }
    }
    targets.foreach { case (course, batch, status) =>
      // recompute guard: an already-complete enrolment is terminal (status is monotonic) -> skip the recompute
      if (status != 2) recomputeNoContext(userId, course, batch, scope, ctx)
    }
  }

  private def recomputeNoContext(userId: String, courseId: String, batchId: String, scope: String, ctx: RequestContext): Unit = {
    val leafNodes = hierarchyRelationsUtil.getLeafNodes(courseId, courseId, ctx)
    if (leafNodes.isEmpty) return
    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    scope match {
      case "collection" =>
        // NoContext Collection lands every leaf at (collection, collection) - clients consume at the root, so one slice has the whole tree
        rows.addAll(readConsumption(userId, courseId, courseId, ctx))
      case _ =>
        // content: status lives at (leaf, leaf, leaf) -> point-read each leaf
        leafNodes.foreach(l => rows.addAll(readLeaf(userId, l, ctx)))
    }
    if (CollectionUtils.isEmpty(rows)) return
    val contentStatusMap = activityAggUtil.getContentStatusFromContents(rows)
    rollupFromStatusMap(userId, courseId, batchId, contentStatusMap, storeContentStatus = scope == "collection", ctx)
  }

  // the user's active, top-level enrolments (synthetic child batches "parent:child" excluded); returns (courseId, batchId, status)
  private def activeTopLevelEnrolments(userId: String, ctx: RequestContext): List[(String, String, Int)] = {
    val filters = new util.HashMap[String, AnyRef]() {{ put("userid", userId) }}
    val rows = cassandraOperation.getRecords(enrolmentDBInfo.getKeySpace, enrolmentDBInfo.getTableName,
      filters.asInstanceOf[util.Map[String, AnyRef]], null, ctx)
      .getResult.getOrDefault(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]])
      .asInstanceOf[util.List[util.Map[String, AnyRef]]]
    rows.asScala.toList.flatMap { row =>
      val course = Option(row.get("courseId")).map(_.toString).orNull
      val batch = Option(row.get("batchId")).map(_.toString).orNull
      val active = Option(row.get("active")).forall(a => a.toString.toBoolean)
      val status = Option(row.get("status")).map(_.asInstanceOf[Number].intValue()).getOrElse(0)
      if (course != null && batch != null && active && !batch.contains(":")) Some((course, batch, status)) else None
    }
  }

  // point-read a single content-level completion at its NoContext Content key (leaf, leaf, leaf)
  private def readLeaf(userId: String, leaf: String, ctx: RequestContext): util.List[util.Map[String, AnyRef]] = {
    val filters = new util.HashMap[String, AnyRef]() {{
      put("userid", userId); put("collectionid", leaf); put("contextid", leaf); put("contentid", leaf)
    }}
    cassandraOperation.getRecords(consumptionDBInfo.getKeySpace, CONSUMPTION_TABLE,
      filters.asInstanceOf[util.Map[String, AnyRef]], null, ctx)
      .getResult.getOrDefault(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]])
      .asInstanceOf[util.List[util.Map[String, AnyRef]]]
  }

  private def completedCountOf(a: UserEnrolmentAgg): Int =
    a.activityAgg.aggregates.getOrElse("completedCount", 0.0).toInt

  private def writeActivityAggregates(aggs: List[UserEnrolmentAgg], ctx: RequestContext): Unit = {
    val aggQueries = aggs.map(a => activityAggUtil.createActivityAggUpdateMap(a.activityAgg)).asJava
    if (!aggQueries.isEmpty)
      cassandraOperation.batchUpdateWithPutAll(activityAggDBInfo.getKeySpace, activityAggDBInfo.getTableName, aggQueries, ctx)
  }

  // update every node's enrolment row in this tree; matches on courseid ∈ tree AND this LP's batchid (standalone enrolments untouched)
  private def writeAllNodeEnrolments(userId: String, rootId: String, batchId: String,
                                     enrolRows: List[util.Map[String, AnyRef]],
                                     nodeProgress: Map[String, (Int, List[String])],
                                     allLeavesOf: Map[String, List[String]],
                                     contentStatusMap: Map[String, ContentStatus], storeContentStatus: Boolean,
                                     isLpRoot: Boolean, ctx: RequestContext): Set[String] = {
    val completedNow = scala.collection.mutable.Set[String]()
    val guard = EnrolmentGuard.condition
    enrolRows.foreach { row =>
      // createResponse maps DB columns to camelCase (courseid->courseId, batchid->batchId)
      val nodeId = Option(row.get("courseId")).map(_.toString).orNull
      val nodeCtx = Option(row.get("batchId")).map(_.toString).orNull
      // This LP only (root=batchId, child=batchId:childId); a standalone enrolment's batchid differs (§4).
      val expectedCtx = if (nodeId == rootId) batchId else batchId + ":" + nodeId
      nodeProgress.get(nodeId).filter(_ => nodeCtx == expectedCtx).foreach { case (completedCount, requiredLeaves) =>
        val required = requiredLeaves.size
        val status = activityAggUtil.getCompletionStatus(completedCount, required)
        val pct = activityAggUtil.getCompletionPercentage(completedCount, required)
        val currentStatus = intOf(row.get("status"))
        if (status == 2) completedNow += nodeId
        val rootOwnedByLp = isLpRoot && nodeId == rootId
        // NoContext Content is resolve-on-read: no stored map (a content-level completion belongs to every course containing the leaf)
        val delta: util.Map[String, AnyRef] =
          if (storeContentStatus) ViewerAggregatorActor.contentStatusDelta(row.get("contentStatus"),
            allLeavesOf.getOrElse(nodeId, requiredLeaves)
              .flatMap(l => contentStatusMap.get(l).map(cs => l -> Integer.valueOf(cs.status).asInstanceOf[AnyRef])).toMap)
          else new util.HashMap[String, AnyRef]()
        val scalarsChanged = !rootOwnedByLp && (status != currentStatus || completedCount != intOf(row.get("progress")) ||
          pct != intOf(Option(row.get("completionPercentage")).getOrElse(row.get("completionpercentage"))))
        val terminal = EnrolmentGuard.skipsCompleted && currentStatus == 2
        if (!terminal && (scalarsChanged || !delta.isEmpty)) {
          val selectMap = new util.LinkedHashMap[String, AnyRef]() {{
            put("userid", userId); put("courseid", nodeId); put("batchid", nodeCtx)
          }}
          val setValues = new util.LinkedHashMap[String, AnyRef]()
          if (scalarsChanged) {
            setValues.put("progress", Integer.valueOf(completedCount))
            setValues.put("status", Integer.valueOf(status))
            setValues.put("completionpercentage", Integer.valueOf(pct))
            if (status == 2 && currentStatus != 2) setValues.put("completedon", new java.util.Date())
          }
          val appends = if (delta.isEmpty) EnrolmentGuard.NoAppends
            else util.Collections.singletonMap[String, util.Map[String, AnyRef]]("contentstatus", delta)
          val applied = cassandraOperation.updateRecordIf(enrolmentDBInfo.getKeySpace, enrolmentDBInfo.getTableName,
            selectMap, setValues, appends, guard, ctx)
          if (!applied) logger.info(ctx, s"viewer.rollup: enrolment write not applied (completed or missing) | user=$userId course=$nodeId batch=$nodeCtx")
          // events once per completion: only the write that moved the row to 2 publishes them
          if (applied && status == 2 && currentStatus != 2 && !rootOwnedByLp) {
            logger.info(ctx, s"viewer.rollup: node completed | user=$userId course=$nodeId batch=$nodeCtx")
            publishCompletionEvents(userId, nodeId, nodeCtx, ctx)
            creditCompetencies(userId, nodeId, nodeCtx, isLpRoot, ctx)
          }
        }
      }
    }
    // Nodes whose leaves are ALL complete, taken straight from the hierarchy rollup.
    //
    // WHY NOT JUST THE LOOP ABOVE: that only sees a node when a `user_enrolments` row exists at
    // `<rootBatch>:<courseId>`. The child-batch fan-out that would create those rows is a deferred
    // Learning-Path feature, so for an LP-nested course there is usually no row - the node never
    // entered `completedNow`, `LpProgressionEngine.creditCompleted` got an empty set, and nothing
    // was credited until the whole PATH finished, at which point every skill landed at once from
    // the root. A learner who finished two courses and stopped had nothing recorded at all.
    //
    // `nodeProgress` is computed from the published hierarchy and the content status the rollup
    // already reads, so it knows a course is finished whether or not anyone enrolled into it.
    // Re-crediting on later passes is harmless: completion evidence is idempotent per source
    // (CompetencyLedger.append).
    val completedByProgress = nodeProgress.collect {
      case (nodeId, (done, requiredLeaves))
        if requiredLeaves.nonEmpty &&
           activityAggUtil.getCompletionStatus(done, requiredLeaves.size) == 2 => nodeId
    }.toSet

    val union = (completedNow ++ completedByProgress).toSet
    // Diagnostic: per-course crediting depends entirely on this set. `fromRows` is what the
    // enrolment-row loop saw; `fromProgress` is the hierarchy-derived fallback. If fromProgress is
    // empty while courses are visibly complete, nodeProgress is not carrying them.
    logger.info(ctx, s"viewer.rollup: completedNow | user=$userId root=$rootId " +
      s"fromRows=[${completedNow.mkString(",")}] fromProgress=[${completedByProgress.mkString(",")}] " +
      s"nodeProgress=[${nodeProgress.map { case (n, (d, l)) => s"$n:$d/${l.size}" }.mkString(",")}]")
    union
  }

  /**
   * Credits a standalone course's tagged competencies. LP-nested courses are credited by
   * LpProgressionEngine, which also has the LP's framework and its question sets.
   */
  private def creditCompetencies(userId: String, nodeId: String, nodeBatchId: String,
                                 isLpRoot: Boolean, ctx: RequestContext): Unit = {
    if (isLpRoot) return
    try {
      val competency = lpProgression.competencyService
      competency.frameworkOf(nodeId, ctx).foreach { fw =>
        competency.onNodeCompleted(userId, fw, nodeId, nodeBatchId, isRoot = false, System.currentTimeMillis(), ctx)
        competency.onAssessed(userId, fw, nodeId, nodeBatchId,
          competency.attemptedQuestionSets(userId, nodeId, nodeBatchId, ctx), ctx)
      }
    } catch {
      case ex: Exception =>
        logger.error(ctx, s"viewer.rollup: competency credit failed | user=$userId course=$nodeId", ex)
    }
  }

  // on completion: same events as the legacy activity-aggregator — issue-certificate + enrol-complete audit (best-effort; a kafka hiccup must not fail the rollup)
  private def publishCompletionEvents(userId: String, courseId: String, batchId: String, ctx: RequestContext): Unit = {
    try {
      certificateUtil.publishCertificateIssueEvent(userId, courseId, batchId, ctx)
      val auditEvent = TelemetryEvent(
        actor = ActorObject(id = userId, `type` = "User"),
        edata = EventData(props = Array("status", "completedon"), `type` = "enrol-complete"),
        context = EventContext(cdata = Array(
          Map("type" -> "CourseBatch", "id" -> batchId).asJava,
          Map("type" -> "Course", "id" -> courseId).asJava
        )),
        `object` = EventObject(id = userId, `type` = "User", rollup = Map("l1" -> courseId).asJava)
      )
      KafkaClient.send(gson.toJson(auditEvent), auditEventTopic)
    } catch {
      case ex: Exception => logger.error(ctx, s"viewer.rollup: completion event publish failed | user=$userId course=$courseId batch=$batchId", ex)
    }
  }

  // clustering-prefix slice on ucc PK (userid, collectionid, contextid); contextId omitted only when absent (no-context read)
  private def readConsumption(userId: String, courseId: String, batchId: String, ctx: RequestContext): util.List[util.Map[String, AnyRef]] = {
    val filters = new util.HashMap[String, AnyRef]() {{
      put("userid", userId)
      put("collectionid", courseId)
      if (batchId != null) put("contextid", batchId)
    }}
    val response = cassandraOperation.getRecords(consumptionDBInfo.getKeySpace, CONSUMPTION_TABLE,
      filters.asInstanceOf[util.Map[String, AnyRef]], null, ctx)
    response.getResult.getOrDefault(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]])
      .asInstanceOf[util.List[util.Map[String, AnyRef]]]
  }

  private def readEnrolments(userId: String, ctx: RequestContext): List[util.Map[String, AnyRef]] = {
    val filters = new util.HashMap[String, AnyRef]() {{ put("userid", userId) }}
    cassandraOperation.getRecords(enrolmentDBInfo.getKeySpace, enrolmentDBInfo.getTableName,
      filters.asInstanceOf[util.Map[String, AnyRef]], null, ctx)
      .getResult.getOrDefault(JsonKey.RESPONSE, new util.ArrayList[util.Map[String, AnyRef]])
      .asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala.toList
  }

  /** Per-user optional_nodes of the root enrolment (empty for strict policy). */
  private def optionalNodesOf(enrolRows: List[util.Map[String, AnyRef]], courseId: String, batchId: String): List[String] =
    enrolRows.find(r => r.get("courseId") == courseId && (batchId == null || r.get("batchId") == batchId))
      .flatMap(r => Option(r.get("optional_nodes")))
      .map(_.asInstanceOf[util.Collection[String]].asScala.toList)
      .getOrElse(List())

  private def intOf(v: AnyRef): Int = Option(v).map(_.asInstanceOf[Number].intValue()).getOrElse(0)

  // for tests
  def configure(ops: CassandraOperation, hru: HierarchyRelationsUtil): ViewerAggregatorActor = {
    cassandraOperation = ops; hierarchyRelationsUtil = hru; carryForwardService = new CarryForwardService(ops); this
  }
}

object ViewerAggregatorActor {
  // contentstatus entries to append: leaves the stored map lacks or holds at a lower status
  private[actor] def contentStatusDelta(existing: AnyRef, fresh: Map[String, AnyRef]): java.util.Map[String, AnyRef] = {
    val stored = Option(existing).map(_.asInstanceOf[java.util.Map[String, AnyRef]]).getOrElse(java.util.Collections.emptyMap[String, AnyRef]())
    val delta = new java.util.HashMap[String, AnyRef]()
    fresh.foreach { case (k, v) =>
      val old = stored.get(k)
      if (old == null || v.asInstanceOf[Number].intValue() > old.asInstanceOf[Number].intValue()) delta.put(k, v)
    }
    delta
  }
}
