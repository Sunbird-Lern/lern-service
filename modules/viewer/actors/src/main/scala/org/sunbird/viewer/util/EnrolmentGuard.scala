package org.sunbird.viewer.util

import org.sunbird.activity.actor.ActivityAggregatorActor

import java.util

// filter_processed_enrolments (default true): a completed enrolment row is never rewritten, as in the legacy aggregator
object EnrolmentGuard {
  def skipsCompleted: Boolean = ActivityAggregatorActor.sharedFilterCompletedEnrolments

  // IF status != 2 AND active != null (active is set on every enrolment, so a missing row is never created); else IF EXISTS
  def condition: util.Map[String, AnyRef] =
    if (skipsCompleted) {
      val c = new util.LinkedHashMap[String, AnyRef]()
      c.put("status", Integer.valueOf(2)); c.put("active", null); c
    } else util.Collections.emptyMap[String, AnyRef]()

  val NoAppends: util.Map[String, util.Map[String, AnyRef]] = util.Collections.emptyMap[String, util.Map[String, AnyRef]]()
}
