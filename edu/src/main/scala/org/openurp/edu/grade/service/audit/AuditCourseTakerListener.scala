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

package org.openurp.edu.grade.service.audit

import org.beangle.commons.collection.Collections
import org.beangle.data.dao.{EntityDao, OqlBuilder}
import org.openurp.base.edu.model.Course
import org.openurp.base.model.Semester
import org.openurp.code.edu.model.CourseType
import org.openurp.edu.clazz.model.CourseTaker
import org.openurp.edu.grade.domain.{AuditPlanContext, AuditPlanListener}
import org.openurp.edu.grade.model.{AuditCourseResult, AuditGroupResult, CourseGrade, CoursePendingWay, Grade}
import org.openurp.edu.miniclazz.model.MiniClazzTaker
import org.openurp.edu.program.domain.AlternativeCourseProvider

import scala.collection.mutable
import scala.compiletime.uninitialized

class AuditCourseTakerListener extends AuditPlanListener {

  var entityDao: EntityDao = uninitialized

  var alternativeCourseProvider: AlternativeCourseProvider = uninitialized

  override def end(context: AuditPlanContext): Unit = {
    if (context.result.passed) return

    val takings = getCourseTakings(context)

    val result = context.result
    val used = Collections.newBuffer[CourseTaking]
    takings foreach { tk =>
      result.getCourseResult(tk.course) foreach { cr =>
        used.addOne(tk)
        updateStatus(tk, cr, cr.groupResult)
      }
    }
    takings.subtractAll(used)

    //剩余一些在读课程，考虑多学期情况和替代
    if (takings.nonEmpty) {
      val courseMap = Collections.newMap[Course, AuditCourseResult]
      for (groupResult <- context.result.groupResults) {
        for (car <- groupResult.courseResults) {
          if !car.passed && !car.predicted then courseMap.put(car.course, car)
        }
      }
      //如果有课程不及格，开始检查多学期开课的课程
      if (courseMap.nonEmpty) {
        val reminded = takings.map(_.course).toSet
        val hasSubCourses = Collections.newSet[Course]
        courseMap.foreach { case (c, cr) =>
          if (c.subCourse.nonEmpty && c.terms > 0 && reminded.contains(c.subCourse.get)) {
            cr.pendingWay = Some(CoursePendingWay.Taking)
            cr.addRemark("在读")
            //有可能是多条。这次我们用filter而不是用find
            takings.filter(x => x.course == c.subCourse.get) foreach { tk =>
              cr.addRemark(tk.label)
              used.addOne(tk)
            }
            hasSubCourses.add(c)
            cr.groupResult.addCourseResult(cr)
          }
        }
        courseMap.subtractAll(hasSubCourses)
        takings.subtractAll(used)
      }
      //如果还有课程不及格，开始检查替代
      if (courseMap.nonEmpty) {
        val reminded = takings.map(_.course).toSet
        val substitutions = alternativeCourseProvider.getAlternatives(context.result.std)
        for (sc <- substitutions if sc.olds.subsetOf(courseMap.keySet) && sc.news.subsetOf(reminded)) {
          for (ori <- sc.olds) {
            val cr = courseMap(ori)
            cr.pendingWay = Some(CoursePendingWay.Taking)
            cr.addRemark("在读")
            cr.addRemark(sc.news.map(_.name).mkString(","))
            takings.find(x => sc.news.contains(x.course)) foreach { tk =>
              cr.addRemark(tk.label)
            }
            cr.groupResult.addCourseResult(cr)
            used.addAll(takings.filter(x => sc.news.contains(x.course)))
          }
        }
        takings.subtractAll(used)
      }
    }
    //如果找不到直接的审核结果,也不能替代的
    val last = getTargetGroupResult(context)
    takings foreach { tk =>
      val target =
        if (null == tk.courseType) None
        else context.getGroup(tk.course, tk.courseType).flatMap(x => result.getGroupResult(x.name)).orElse(last)
      target foreach { t =>
        used.addOne(tk)
        add2Group(tk, t, last.contains(t))
      }
    }

  }

  /** 汇总学生的在读课程，包含常规选课名单(CourseTaker)和专业小课名单(MiniClazzTaker)
   */
  private def getCourseTakings(context: AuditPlanContext): mutable.Buffer[CourseTaking] = {
    val builder = OqlBuilder.from(classOf[CourseTaker], "ct").where("ct.std=:std", context.std)
    builder.where(s"not exists(from ${classOf[CourseGrade].getName} cg where cg.semester=ct.clazz.semester" +
      " and cg.course=ct.clazz.course and cg.std=ct.std and cg.status=:status)", Grade.Status.Published)
    val takings = Collections.newBuffer[CourseTaking]
    entityDao.search(builder) foreach { ct =>
      val courseType = if (null == ct.courseType) ct.clazz.courseType else ct.courseType
      takings.addOne(new CourseTaking(ct.course, ct.semester, Some(ct.clazz.crn), courseType))
    }

    //专业小课不生成正常的教学班选课记录，需要一并计入在读课程
    val miniBuilder = OqlBuilder.from(classOf[MiniClazzTaker], "mt").where("mt.std=:std", context.std)
    miniBuilder.where(s"not exists(from ${classOf[CourseGrade].getName} cg where cg.semester=mt.semester" +
      " and cg.course=mt.course and cg.std=mt.std and cg.status=:status)", Grade.Status.Published)
    entityDao.search(miniBuilder) foreach { mt =>
      //小课的crn实际是学号，没有班级号的含义，不参与展示
      takings.addOne(new CourseTaking(mt.course, mt.semester, None, mt.course.courseType.orNull))
    }
    takings
  }

  private def add2Group(taker: CourseTaking, groupResult: AuditGroupResult, isLast: Boolean): Unit = {
    val cr = groupResult.getCourseResult(taker.course).getOrElse(new AuditCourseResult(taker.course))
    updateStatus(taker, cr, groupResult)
    if (isLast && null != taker.courseType && taker.courseType != groupResult.courseType) {
      cr.addRemark(s"原${taker.courseType.name}")
    }
  }

  /** 获取转换目标课程组审核结果
   *
   * @param context
   * @return
   */
  private def getTargetGroupResult(context: AuditPlanContext): Option[AuditGroupResult] = {
    val result = context.result
    context.coursePlan.program.offsetType.map { electiveType => //FIXME fix user data on offset type
      var groupResult = result.getGroupResult(electiveType.name).orNull
      if (null == groupResult) {
        val groupRs = new AuditGroupResult(electiveType.name, electiveType)
        groupRs.indexno = "99.99"
        groupResult = groupRs
        result.addGroupResult(groupResult)
      }
      groupResult
    }
  }

  private def updateStatus(tk: CourseTaking, cr: AuditCourseResult, groupResult: AuditGroupResult): Unit = {
    cr.pendingWay = Some(CoursePendingWay.Taking)
    cr.addRemark(s"在读 ${tk.label}")
    groupResult.addCourseResult(cr)
  }

  /** 在读课程的统一视图：可能来自常规选课名单(CourseTaker)，也可能来自专业小课名单(MiniClazzTaker)
   */
  private class CourseTaking(val course: Course, val semester: Semester, val crn: Option[String], val courseType: CourseType) {

    /** 学期(教学班号)；小课没有有意义的班级号，仅展示学期 */
    def label: String = crn match
      case Some(c) => s"${semester.code}($c)"
      case None => semester.code
  }

}
