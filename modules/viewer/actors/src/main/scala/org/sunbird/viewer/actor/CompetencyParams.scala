package org.sunbird.viewer.actor

import java.util

import org.sunbird.exception.ProjectCommonException
import org.sunbird.request.Request
import org.sunbird.response.ResponseCode

import scala.collection.JavaConverters._

// Reads CompetencyActor request parameters.
object CompetencyParams {

  def str(r: Request, key: String): Option[String] =
    Option(r.get(key)).map(_.toString.trim).filter(_.nonEmpty)

  def require(r: Request, key: String): String = str(r, key).getOrElse(throw missing(key))

  def missing(key: String): ProjectCommonException =
    new ProjectCommonException(ResponseCode.mandatoryParamsMissing, s"Missing mandatory parameter: $key",
      ResponseCode.CLIENT_ERROR.getResponseCode)

  def strings(r: Request, key: String): Set[String] = stringsOf(r.get(key))

  // None when the key is absent, so an empty list can still clear a value
  def optStrings(r: Request, key: String): Option[Set[String]] =
    Option(r.get(key)).collect { case l: util.List[_] => stringsOf(l) }

  def stringsOf(v: AnyRef): Set[String] = Option(v).collect {
    case l: util.List[_] => l.asScala.map(_.toString.trim).filter(_.nonEmpty).toSet
  }.getOrElse(Set.empty)

  def flag(r: Request, key: String): Boolean = Option(r.get(key)).exists(v => "true".equalsIgnoreCase(v.toString))

  def longOr(r: Request, key: String, default: => Long): Long =
    Option(r.get(key)).collect { case n: Number => n.longValue() }.getOrElse(default)
}
