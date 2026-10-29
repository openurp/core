/*
 * Copyright (C) 2014, The OpenURP Software.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.openurp.std.graduation.service.impl

import org.beangle.commons.cdi.Container
import org.beangle.commons.collection.Collections
import org.beangle.commons.lang.Strings
import org.beangle.data.dao.{EntityDao, OqlBuilder}
import org.beangle.ems.app.rule.RuleEngine
import org.openurp.base.std.model.{Graduate, Student}
import org.openurp.code.service.CodeService
import org.openurp.code.std.model.GraduateType
import org.openurp.std.graduation.config.AuditSetting
import org.openurp.std.graduation.domain.GraduateAuditChecker
import org.openurp.std.graduation.model.{GraduateBatch, GraduateResult, Graduation}
import org.openurp.std.graduation.service.GraduateAuditService

import java.time.Instant
import scala.compiletime.uninitialized

class GraduateAuditServiceImpl extends GraduateAuditService {

  var entityDao: EntityDao = uninitialized
  var codeService: CodeService = uninitialized
  var checkNames: String = "plan"
  var container: Container = uninitialized

  private def getSetting(std: Student): Option[AuditSetting] = {
    val project = std.project
    val q = OqlBuilder.from(classOf[AuditSetting], "setting")
    q.where("setting.project=:project", project)
    q.cacheable(true)
    val settings = entityDao.search(q)
    settings.find(x => x.levels.contains(std.level) && x.within(std.beginOn))
  }

  override def audit(result: GraduateResult): Unit = {
    result.passedItems = None
    result.failedItems = None

    val setting = getSetting(result.std).getOrElse(new AuditSetting)
    runChecks(result)
    val engine = RuleEngine.get(container, setting.gruleIds)
    val results = engine.execute(result)
    results foreach { rs =>
      if (rs._2) {
        result.addPassed(rs._1.title, rs._3)
      } else {
        result.addFailed(rs._1.title, rs._3)
      }
    }
    result.updatedAt = Instant.now
    result.passed = Some(result.passedItems.nonEmpty & result.failedItems.isEmpty)
    //    result.passed foreach{passed=>
    //      if(passed){
    //        result.educationResult = Some(new EducationResult())
    //      }else{
    //
    //      }
    //    }
    entityDao.saveOrUpdate(result)
    initGraduation(result)
  }

  private def runChecks(result: GraduateResult): Unit = {
    Strings.split(checkNames, ",").filter(_.nonEmpty).foreach { name =>
      val checkName = name.trim
      container.getBean[GraduateAuditChecker]("GraduateAuditChecker." + checkName) foreach { checker =>
        val (passed, message) = checker.check(result)
        if (passed) result.addPassed(checkTitle(checkName), message)
        else result.addFailed(checkTitle(checkName), message)
      }
    }
  }

  private def checkTitle(name: String): String = name match
    case "plan" => "计划完成"
    case "debt" => "欠费"
    case other => other

  override def getResult(std: Student, batch: GraduateBatch): Option[GraduateResult] = {
    val query = OqlBuilder.from(classOf[GraduateResult], "result")
    query.where("result.std = :std and result.batch=:batch", std, batch)
    entityDao.search(query).headOption
  }

  override def initResult(std: Student, batch: GraduateBatch): GraduateResult = {
    val result = getResult(std, batch).getOrElse(new GraduateResult(std, batch))
    entityDao.saveOrUpdate(result)
    initGraduation(result)
    result
  }

  override def initResults(codes: collection.Seq[String], batch: GraduateBatch): Int = {
    val chunks = Collections.split(codes.toList, 500)
    var total = 0
    chunks foreach { chunk =>
      val query = OqlBuilder.from(classOf[Student], "std")
      query.where("std.code in(:codes)", chunk)
        .where("std.project = :project", batch.project)
      query.where(s"not exists (from ${classOf[GraduateResult].getName} gr where gr.std = std and gr.batch = :batch)", batch)
      val results = entityDao.search(query).map(new GraduateResult(_, batch))
      entityDao.saveOrUpdate(results)
      total += results.size
    }
    initGraduations(batch)
    total
  }

  override def publish(results: Iterable[GraduateResult], published: Boolean): Unit = {
    for (result <- results if result.passed.contains(true)) {
      result.published = published
      val gquery = OqlBuilder.from(classOf[Graduate], "g")
      gquery.where("g.std=:std", result.std)
      gquery.where("g.season=:season", result.batch.season)
      gquery.param("std", result.std)
      var g: Graduate = null
      entityDao.search(gquery).headOption match
        case None =>
          g = new Graduate
          g.season = result.batch.season
          g.graduateOn = Some(result.batch.graduateOn)
          g.certificateNo = None
          g.std = result.std
        case Some(gs) =>
          g = gs

      if (published) {
        g.graduateOn = Some(result.batch.graduateOn)
        g.result = result.educationResult.get
      } else {
        g.graduateOn = None
      }
      g.updatedAt = Instant.now
      result.locked = published
      result.published = published
      entityDao.saveOrUpdate(g)
      entityDao.saveOrUpdate(result)
    }
  }

  override def initResults(batch: GraduateBatch): Int = {
    val stdQuery = OqlBuilder.from(classOf[Student], "std")
    val graduateOn = batch.graduateOn
    stdQuery.where("std.project = :project", batch.project)
      // 学籍需要在正常毕业和学籍有效期内
      .where(":now between std.graduateOn and std.maxEndOn", graduateOn)
      .where("std.registed=true")
      // 当期在校的
      .where("exists(from std.states as state where state.inschool=true and :graduateOn22 between state.beginOn and state.endOn)", graduateOn.minusDays(10))
      // 本毕业季没有数据
      .where(s"not exists(from  ${classOf[GraduateResult].getName} gr where gr.std=std and gr.batch = :batch)", batch)
      // 也没有其他的已毕业数据(可能毕业日期和批次日期有误差）
      .where(s"not exists(from  ${classOf[Graduate].getName} ga where ga.std=std and ga.graduateOn <= :dateOn)", graduateOn.minusDays(60))
      // 其他毕业批次也没有通过的记录
      .where(s"not exists(from  ${classOf[GraduateResult].getName} ar where ar.std=std and ar.passed=true and ar.batch<>:batch)", batch)
    val results = entityDao.search(stdQuery).map(new GraduateResult(_, batch))
    entityDao.saveOrUpdate(results)
    initGraduations(batch)
    pruneGraduations(batch)
    results.size
  }

  override def removeErrorResults(batch: GraduateBatch): Int = {
    val query = OqlBuilder.from(classOf[GraduateResult], "result")
    query.where("result.batch=:batch", batch)
    query.where("result.published = false")
    query.where("result.std.registed != true or not(:now between result.std.graduateOn and result.std.maxEndOn)", batch.graduateOn)
    val results = entityDao.search(query)
    if (results.nonEmpty) {
      val graduationQuery = OqlBuilder.from(classOf[Graduation], "g")
      graduationQuery.where("g.batch=:batch and g.std in (:stds)", batch, results.map(_.std))
      entityDao.remove(entityDao.search(graduationQuery))
    }
    entityDao.remove(results)
    results.size
  }

  /** 为批次内已有毕业审核结果补齐预计毕业信息
   */
  private def initGraduations(batch: GraduateBatch): Int = {
    val results = entityDao.findBy(classOf[GraduateResult], "batch" -> batch)
    if (results.isEmpty) {
      0
    } else {
      val existing = entityDao.findBy(classOf[Graduation], "batch" -> batch).map(_.std.id).toSet
      val graduateTypes = codeService.get(classOf[GraduateType])
      val newOnes = results.filterNot(r => existing.contains(r.std.id)).map(r => newGraduation(r, graduateTypes))
      entityDao.saveOrUpdate(newOnes)
      newOnes.size
    }
  }

  /** 清理没有对应毕业审核结果的预计毕业信息
   */
  private def pruneGraduations(batch: GraduateBatch): Int = {
    val graduations = entityDao.findBy(classOf[Graduation], "batch" -> batch)
    if (graduations.isEmpty) {
      0
    } else {
      val stdIds = entityDao.findBy(classOf[GraduateResult], "batch" -> batch).map(_.std.id).toSet
      val stale = graduations.filterNot(g => stdIds.contains(g.std.id))
      if (stale.nonEmpty) entityDao.remove(stale)
      stale.size
    }
  }

  private def initGraduation(result: GraduateResult): Unit = {
    val query = OqlBuilder.from(classOf[Graduation], "g")
    query.where("g.std=:std and g.batch=:batch", result.std, result.batch)
    if (entityDao.search(query).isEmpty) {
      val graduateTypes = codeService.get(classOf[GraduateType])
      entityDao.saveOrUpdate(newGraduation(result, graduateTypes))
    }
  }

  private def newGraduation(result: GraduateResult, graduateTypes: collection.Seq[GraduateType]): Graduation = {
    val graduation = new Graduation()
    graduation.std = result.std
    graduation.batch = result.batch
    graduation.planPassed = result.passed.contains(true)
    graduation.gpa = 0d
    graduation.wms = 0d
    graduation.graduateType = graduateTypeOf(result.std, graduateTypes)
    graduation.mobileVerified = false
    graduation.degreeApplied = false
    graduation
  }

  private def graduateTypeOf(std: Student, graduateTypes: collection.Seq[GraduateType]): GraduateType = {
    val code = if (std.graduationDeferred) "2" else "1"
    graduateTypes.find(_.code == code).orElse(graduateTypes.headOption)
      .getOrElse(throw new RuntimeException("缺少毕业生类型代码"))
  }
}
