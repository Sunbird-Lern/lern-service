package org.sunbird.viewer.util

import org.sunbird.activity.actor.ActivityAggregatorActor

import java.util

// filter_processed_enrolments (default true): a completed enrolment row is never rewritten, as in the legacy aggregator
object EnrolmentGuard {
  def skipsCompleted: Boolean = ActivityAggregatorActor.sharedFilterCompletedEnrolments

  def condition: util.Map[String, AnyRef] =
    if (skipsCompleted) util.Collections.singletonMap[String, AnyRef]("status", Integer.valueOf(2))
    else util.Collections.emptyMap[String, AnyRef]()

  val NoAppends: util.Map[String, util.Map[String, AnyRef]] = util.Collections.emptyMap[String, util.Map[String, AnyRef]]()
}
