/*-
 * ========================LICENSE_START=================================
 * DropProject
 * %%
 * Copyright (C) 2019 Pedro Alves
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *      http://www.apache.org/licenses/LICENSE-2.0
 * 
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * =========================LICENSE_END==================================
 */
package org.dropproject.services

import jakarta.persistence.EntityNotFoundException
import org.apache.commons.io.FileUtils
import org.dropproject.Constants
import org.dropproject.controllers.BaseSubmissionNotFoundException
import org.dropproject.controllers.DivergentCheckpointException
import org.dropproject.controllers.InvalidProjectGroupException
import org.dropproject.controllers.InvalidProjectStructureException
import org.dropproject.controllers.MaxChangedLinesExceededException
import org.dropproject.controllers.UploadController
import org.dropproject.dao.*
import org.dropproject.data.ApiClient
import org.dropproject.data.AuthorDetails
import org.dropproject.data.SubmissionInfo
import org.dropproject.data.SubmissionResult
import org.dropproject.data.TestType
import org.dropproject.extensions.existsCaseSensitive
import org.dropproject.extensions.realName
import org.dropproject.extensions.sanitize
import org.dropproject.forms.SubmissionMethod
import org.dropproject.forms.UploadForm
import org.dropproject.repository.*
import org.dropproject.storage.StorageService
import org.mozilla.universalchardet.UniversalDetector
import org.slf4j.LoggerFactory
import org.dropproject.config.DropProjectProperties
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.MessageSource
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.validation.BindingResult
import org.springframework.web.multipart.MultipartFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.UnsupportedCharsetException
import java.nio.file.Paths
import java.security.Principal
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.*
import java.util.concurrent.Executor
import jakarta.servlet.http.HttpServletRequest


/**
 * Contains functionality related with Submissions (for example, get submissions from the database).
 */
@Service
@EnableAsync
class SubmissionService(
    val submissionRepository: SubmissionRepository,
    val gitSubmissionRepository: GitSubmissionRepository,
    val submissionGitInfoRepository: SubmissionGitInfoRepository,
    val gitClient: GitClient,
    val submissionReportRepository: SubmissionReportRepository,
    val assignmentTeacherFiles: AssignmentTeacherFiles,
    val buildReportBuilder: BuildReportBuilder,
    val storageService: StorageService,
    val projectGroupRepository: ProjectGroupRepository,
    val projectGroupService: ProjectGroupService,
    val i18n: MessageSource,
    val buildWorker: BuildWorker,
    val asyncExecutor: Executor,
    val zipService: ZipService,
    val assignmentRepository: AssignmentRepository,
    val dropProjectProperties: DropProjectProperties,
    val cooloffOverrideService: CooloffOverrideService,
    val pomValidator: PomValidator,
    val rebuildStatusRepository: RebuildStatusRepository,
    val sourceDiffService: SourceDiffService,
    val defenseService: DefenseService,
    val requiredTestsService: RequiredTestsService,
    val submissionWindowService: SubmissionWindowService,
    val assigneeRepository: AssigneeRepository,
    val clock: Clock,
    val teacherAuthorizationService: TeacherAuthorizationService
) {

    val LOG = LoggerFactory.getLogger(this.javaClass.name)

    @Value("\${delete.original.projectFolder:true}")
    val deleteOriginalProjectFolder : Boolean = true

    @Value("\${spring.web.locale}")
    val currentLocale : Locale = Locale.getDefault()

    /**
     * Returns all the SubmissionInfo objects related with [assignment].
     * @param assignment is the target Assignment
     * @param retrieveReport if true, retrieves the build report associated with each submission
     * @return an ArrayList with SubmissionInfo objects
     */
    fun getSubmissionsList(assignment: Assignment, retrieveReport: Boolean = true): ArrayList<SubmissionInfo> {

        val submissions = submissionRepository
            .findByAssignmentId(assignment.id)
            .filter { it.getStatus() != SubmissionStatus.DELETED }

        val submissionsByGroup = submissions.groupBy { it.group }

        val submissionInfoList = ArrayList<SubmissionInfo>()
        for ((group, submissionList) in submissionsByGroup) {
            val sortedSubmissionList =
                submissionList.sortedWith(compareByDescending<Submission> { it.submissionDate }
                    .thenByDescending { it.statusDate })

            // check if some submission has been marked as final. in that case, that goes into the start of the list
            var lastSubmission = sortedSubmissionList[0]
            for (submission in sortedSubmissionList) {
                if (submission.markedAsFinal) {
                    lastSubmission = submission
                    break
                }
            }

            if (retrieveReport) {
                val reportElements = submissionReportRepository.findBySubmissionIdOrderByIdAsc(lastSubmission.id)
                lastSubmission.reportElements = reportElements

                lastSubmission.buildReport?.let { buildReportDB ->
                    val mavenizedProjectFolder = assignmentTeacherFiles.getProjectFolderAsFile(lastSubmission,
                        lastSubmission.getStatus() == SubmissionStatus.VALIDATED_REBUILT)
                    val buildReport = buildReportBuilder.build(buildReportDB.buildReport.split("\n"),
                        mavenizedProjectFolder.absolutePath, assignment, lastSubmission)
                    lastSubmission.ellapsed = buildReport.elapsedTimeJUnit()
                    lastSubmission.teacherTests = buildReport.junitSummaryAsObject(TestType.TEACHER)
                    lastSubmission.hiddenTests = buildReport.junitSummaryAsObject(TestType.HIDDEN)
                    if (buildReport.jacocoResults.isNotEmpty()) {
                        lastSubmission.coverage = buildReport.jacocoResults[0].lineCoveragePercent
                    }
                    lastSubmission.testResults = buildReport.testResults()
                }
            }

            submissionInfoList.add(SubmissionInfo(group, lastSubmission, sortedSubmissionList))
        }

        return submissionInfoList
    }

    /**
     * Marks a [Submission] as final, and all other submissions for the same group and assignment as not final
     * @param submission is the Submission to mark as final
     */
    fun markAsFinal(submission: Submission) {
        val otherSubmissions = submissionRepository.findByGroupAndAssignmentIdOrderBySubmissionDateDescStatusDateDesc(submission.group, submission.assignmentId)
        for (otherSubmission in otherSubmissions) {
            otherSubmission.markedAsFinal = false
            submissionRepository.save(otherSubmission)
        }

        submission.markedAsFinal = true
    }

    /**
     * Handles all the student submission process through upload
     */
    fun uploadSubmission(
        bindingResult: BindingResult,
        uploadForm: UploadForm,
        request: HttpServletRequest,
        principal: Principal,
        file: MultipartFile,
        assignmentRepository: AssignmentRepository,  // have to pass this repository to avoid circular references
        assignmentService: AssignmentService,  // have to pass this repository to avoid circular references
        submissionMode: SubmissionMode
    ): ResponseEntity<SubmissionResult> {
        if (bindingResult.hasErrors()) {
            return ResponseEntity.internalServerError().body(SubmissionResult(error="Internal error"))
        }

        if (uploadForm.assignmentId == null) {
            throw IllegalArgumentException("assignmentId is null")
        }

        val assignmentId =
            uploadForm.assignmentId ?: throw IllegalArgumentException("Upload form is missing the assignmentId")

        val assignment = assignmentRepository.findById(assignmentId).orElse(null)
            ?: throw IllegalArgumentException("assignment ${assignmentId} is not registered")

        if (assignment.submissionMethod != SubmissionMethod.UPLOAD) {
            throw IllegalArgumentException("this assignment doesnt accept upload submissions")
        }

        // A maven-structured submission has to carry the pom.xml of the project, and the plugin only started
        // including it in MIN_PLUGIN_VERSION_FOR_MAVEN_SUBMISSIONS. An older one would always be refused by
        // the structure validation, with an error about a pom.xml the student never had to write, so it is
        // told what the real problem is instead. Scripts written against the API build their own zip, so
        // they are left to it.
        if (assignment.submissionStructure == SubmissionStructure.MAVEN &&
            !ApiClient.of(request).meets(Constants.MIN_PLUGIN_VERSION_FOR_MAVEN_SUBMISSIONS)) {
            throw IllegalArgumentException(i18n.getMessage("error.plugin.maven.unsupported",
                arrayOf(Constants.MIN_PLUGIN_VERSION_FOR_MAVEN_SUBMISSIONS.toString()), currentLocale))
        }

        val isAuthorizedTeacher = teacherAuthorizationService.isAuthorizedTeacher(assignment, principal.realName(), request)

        // TODO: Validate assignment due date

        if (!isAuthorizedTeacher) {

            if (!assignment.active) {
                throw AccessDeniedException("Submissions are not open to this assignment")
            }

            assignmentService.checkAssignees(uploadForm.assignmentId!!, principal.realName())

            if (!assignment.acceptsClientIp(request.remoteAddr)) {
                throw Assignment.NetworkNotAllowedException(assignment.id, request.remoteAddr)
            }

            submissionWindowService.check(assignment)
        }

        if (assignment.cooloffPeriod != null && !isAuthorizedTeacher) {
            val lastSubmission = getLastSubmission(principal, assignment.id)
            if (lastSubmission != null) {
                val nextSubmissionTime = calculateCoolOff(lastSubmission, assignment)
                if (nextSubmissionTime != null) {
                    val tRemaining = nextSubmissionTime.format(
                        DateTimeFormatter.ofPattern("HH:mm"))
                    LOG.warn("[${principal.realName()}] can't submit because he is in cool-off period")
                    throw AccessDeniedException("[${principal.realName()}] can't submit because he is in cool-off period, submit again at $tRemaining")
                }
            }
        }

        val originalFilename = file.originalFilename ?: throw IllegalArgumentException("Missing originalFilename")

        if (!originalFilename.endsWith(".zip", ignoreCase = true)) {
            return ResponseEntity.internalServerError().body(SubmissionResult(error=i18n.getMessage("error.file.not.zip", null, currentLocale)))
        }

        LOG.debug("[${principal.realName()}] uploaded ${originalFilename}")
        val projectFolder: File? = storageService.store(file, assignment.id)

        if (projectFolder != null) {

            val topLevelEntries = projectFolder.listFiles()
            if (topLevelEntries != null) {
                val directories = topLevelEntries.filter {
                    it.isDirectory && !it.name.startsWith("__MACOSX") && !it.name.startsWith(".")
                }

                val hasAuthorsInRoot = File(projectFolder, "AUTHORS.txt").existsCaseSensitive()
                val hasSingleDirectory = directories.size == 1
                val hasAuthorsInsideDirectory = hasSingleDirectory &&
                        File(directories[0], "AUTHORS.txt").existsCaseSensitive()

                if (!hasAuthorsInRoot && hasSingleDirectory && hasAuthorsInsideDirectory) {
                    return ResponseEntity.internalServerError()
                        .body(SubmissionResult(error = i18n.getMessage("error.zip.wrapped.folder", null, currentLocale)))
                }
            }

            val authors = getProjectAuthors(File(projectFolder, "AUTHORS.txt"))
            LOG.info("[${authors.joinToString(separator = "|")}] Received ${originalFilename}")

            // check if the principal is one of group elements
            if (authors.filter { it.number == principal.realName() }.isEmpty()) {
                throw InvalidProjectStructureException(i18n.getMessage("student.submit.notAGroupElement", null, currentLocale)
                )
            }

            checkGroup(assignment, authors.map { it.number }, principal.realName(), isAuthorizedTeacher)

            val group = projectGroupService.getOrCreateProjectGroup(authors)

            // verify that there is not another submission with the Submitted status
            val existingSubmissions = submissionRepository
                .findByGroupAndAssignmentIdOrderBySubmissionDateDescStatusDateDesc(group, assignment.id)
                .filter { it.getStatus() != SubmissionStatus.DELETED }
            for (submission in existingSubmissions) {
                if (submission.getStatus() == SubmissionStatus.SUBMITTED) {
                    LOG.info("[${authors.joinToString(separator = "|")}] tried to submit before the previous one has been validated")
                    return ResponseEntity.internalServerError()
                        .body(SubmissionResult(error=i18n.getMessage("student.submit.pending", null, currentLocale)))
                }
            }

            // on the first phase of a defense, the submission is only a checkpoint of the code the student had
            // already submitted to the project assignment, and not yet the requested changes. The phase is per
            // student: a student who hasn't passed the first one stays there even after the instructions are released
            val isDefenseCheckpoint = assignment.isDefense() &&
                    defenseService.defensePhaseFor(assignment, principal, request) == 1

            // a submission to a defense assignment is supposed to be a bounded set of changes on top of the group's
            // code for the linked project assignment, so measure how much it diverges from it
            val baseDivergenceLines = if (assignment.isDefense()) {
                val baseSubmission = findBaseSubmission(assignment, principal.realName())
                if (baseSubmission == null && !request.isUserInRole("TEACHER")) {
                    throw BaseSubmissionNotFoundException(i18n.getMessage("student.submit.noBaseSubmission",
                        arrayOf(assignment.baseAssignmentId!!), currentLocale))
                }
                // teachers try the defense out without ever having submitted to the project assignment, so they are
                // not required to have one and there is simply nothing to measure their submission against
                baseSubmission?.let {
                    withSubmittedCode(it) { baseFolder -> sourceDiffService.countChangedLines(baseFolder, projectFolder) }
                }
            } else {
                null
            }

            // on the first phase, the student is only proving that they can build and submit the code they had
            // already submitted, so anything other than exactly that code is refused
            if (isDefenseCheckpoint && baseDivergenceLines != null && baseDivergenceLines > 0) {
                LOG.info("[${authors.joinToString(separator = "|")}] checkpoint diverges from the submission to " +
                        "${assignment.baseAssignmentId} in ${baseDivergenceLines} line(s)")
                throw DivergentCheckpointException(i18n.getMessage("student.submit.divergentCheckpoint",
                    arrayOf(assignment.baseAssignmentId), currentLocale))
            }

            // the line budget only applies to the defense itself: on the first phase the submission has to be the
            // original code anyway, which was just checked
            val maxChangedLines = assignment.maxChangedLines
            if (!isDefenseCheckpoint && maxChangedLines != null &&
                baseDivergenceLines != null && baseDivergenceLines > maxChangedLines) {
                LOG.info("[${authors.joinToString(separator = "|")}] submission changes ${baseDivergenceLines} lines, " +
                        "but only ${maxChangedLines} are allowed")
                // the counts are only logged: telling the students the budget would turn it into a target
                throw MaxChangedLinesExceededException(i18n.getMessage("student.submit.maxChangedLinesExceeded",
                    null, currentLocale))
            }

            // the cool-off period is measured from the submission date, so it comes from the same clock
            val now = Date.from(clock.instant())
            val submission = Submission(
                submissionId = projectFolder.name, submissionDate = now,
                status = SubmissionStatus.SUBMITTED.code, statusDate = now, assignmentId = assignment.id,
                assignmentGitHash = assignment.gitCurrentHash, submitterUserId = principal.realName(),
                submissionFolder = projectFolder.relativeTo(storageService.rootFolder()).path,
                submissionMode = submissionMode
            )
            submission.group = group
            submission.baseDivergenceLines = baseDivergenceLines
            submission.defenseCheckpoint = isDefenseCheckpoint
            saveSubmissionAndUpdateAssignmentMetrics(submission)

            buildSubmission(
                projectFolder,
                assignment,
                authors.joinToString(separator = "|"),
                submission,
                asyncExecutor,
                principal = principal
            )

            // a checkpoint's build report has nothing to tell the student, so they go back to the upload page
            return ResponseEntity.ok(SubmissionResult(submissionId = submission.id,
                redirectTo = if (isDefenseCheckpoint) "upload/${assignment.id}" else null))
        }

        return ResponseEntity.internalServerError().body(SubmissionResult(error=i18n.getMessage("student.submit.fileError", null, currentLocale)))

    }

    /**
     * Searches for the [Submission] that the submissions to [assignment] must be compared with, that is, the version
     * that the submitter's groups sent to the linked project assignment ([Assignment.baseAssignmentId]) and that the
     * defense is supposed to start from.
     *
     * The submission that was marked as final is the one that counts, since that's the version the teacher considers
     * to be the group's work. If the group has none, the last validated submission made before the project
     * assignment's due date is used instead: the code that was submitted after the deadline is usually the group
     * experimenting with a project that was already delivered, and it would be unfair to make them defend it (the
     * more so because a checkpoint that doesn't pass the tests keeps them out of the defense). Deleted submissions
     * are never used, since deletion only sets the status, leaving markedAsFinal untouched.
     *
     * All the groups that the submitter belongs to are searched, and not just the group of the submission being made,
     * because the group that did the project is frequently not the one that is defending it (e.g. a project made in
     * pairs that is defended individually).
     *
     * A continuation starts from the same submission, chosen in the same way: it is the code the group delivered.
     *
     * @param assignment is the defense or continuation [Assignment] that is being submitted to
     * @param submitterUserId is a String identifying the user that is submitting
     *
     * @return a Submission or null, either if [assignment] is not linked to another assignment or if the submitter
     * has nothing that the defense (or continuation) can be based on
     */
    fun findBaseSubmission(assignment: Assignment, submitterUserId: String): Submission? {
        val baseAssignmentId = assignment.baseAssignmentId ?: return null

        val groups = projectGroupRepository.getGroupsForAuthor(submitterUserId)
        if (groups.isEmpty()) {
            return null
        }

        submissionRepository
            .findFirstByGroupInAndAssignmentIdAndMarkedAsFinalTrueAndStatusNotOrderBySubmissionDateDesc(groups,
                baseAssignmentId, SubmissionStatus.DELETED.code)
            ?.let { return it }

        // the project assignment may have been deleted after the defense was created, in which case there is no
        // deadline to respect and every submission that survived it is a candidate
        val baseAssignment = assignmentRepository.findById(baseAssignmentId).orElse(null)

        return submissionRepository
            .findByGroupInAndAssignmentIdOrderBySubmissionDateDescStatusDateDesc(groups, baseAssignmentId)
            .firstOrNull {
                it.getStatus() in setOf(SubmissionStatus.VALIDATED, SubmissionStatus.VALIDATED_REBUILT) &&
                        baseAssignment?.overdue(it) != true
            }
    }

    /**
     * Whether the student [userId] may download the original (not mavenized) files of [submission], which must have
     * been made by one of their groups. They may if it is their last submission to an assignment that lets students
     * download it, or if it is the submission that they start from on an active defense or continuation of its
     * assignment (see [findBaseSubmission] and, for continuations, [ContinuationStart]).
     */
    fun studentMayDownloadOriginal(submission: Submission, userId: String): Boolean {
        val assignment = assignmentRepository.findById(submission.assignmentId).orElse(null)
        if (assignment?.studentsCanDownloadLastSubmission == true) {
            val groups = projectGroupRepository.getGroupsForAuthor(userId)
            val lastSubmission = submissionRepository.findFirstByGroupInAndAssignmentIdAndStatusNotOrderBySubmissionDateDesc(
                groups, submission.assignmentId, SubmissionStatus.DELETED.code)
            if (lastSubmission?.id == submission.id) {
                return true
            }
        }

        return assignmentRepository.findAllByBaseAssignmentId(submission.assignmentId)
            .filter { it.active && !it.archived }
            .any { linkedAssignment ->
                // a continuation only starts from a submission that passes the required tests (the others start
                // from the reference solution), so that's the only one that it lets the student download
                findBaseSubmission(linkedAssignment, userId)?.id == submission.id &&
                        (!linkedAssignment.isContinuation() || passesTheRequiredTests(submission, linkedAssignment))
            }
    }

    /**
     * What a student starts from on the continuation [assignment]: the [baseSubmission] of their group to the
     * assignment it continues, if it passes the tests that assignment required (see
     * [RequiredTestsService.passesTheRequiredTests]), or its reference solution otherwise (see
     * [ReferenceSolutionService]). [baseSubmissionFailsTests] tells apart a group whose submission fails those
     * tests from one that has no submission at all, so that the student can be told why.
     */
    data class ContinuationStart(val baseSubmission: Submission?, val baseSubmissionFailsTests: Boolean = false)

    /**
     * What [userId] starts from on the continuation [assignment], or null once they have started, i.e. once one of
     * their groups has submitted to it: from then on, they continue from their own submissions.
     */
    fun continuationStart(assignment: Assignment, userId: String): ContinuationStart? {
        val groups = projectGroupRepository.getGroupsForAuthor(userId)
        val hasStarted = groups.isNotEmpty() && submissionRepository
            .findFirstByGroupInAndAssignmentIdAndStatusNotOrderBySubmissionDateDesc(groups, assignment.id,
                SubmissionStatus.DELETED.code) != null
        if (hasStarted) {
            return null
        }

        val baseSubmission = findBaseSubmission(assignment, userId) ?: return ContinuationStart(baseSubmission = null)
        return if (passesTheRequiredTests(baseSubmission, assignment)) {
            ContinuationStart(baseSubmission)
        } else {
            ContinuationStart(baseSubmission = null, baseSubmissionFailsTests = true)
        }
    }

    /**
     * Checks that [baseSubmission], made to the assignment that the continuation [assignment] continues, is good
     * enough to continue from, i.e. that it passes the tests that the previous assignment required.
     */
    private fun passesTheRequiredTests(baseSubmission: Submission, assignment: Assignment): Boolean {
        val baseAssignment = assignmentRepository.findById(baseSubmission.assignmentId).orElse(null) ?: return false
        return requiredTestsService.passesTheRequiredTests(baseSubmission, baseAssignment, assignment)
    }

    /**
     * Checks that a group, made of [authorIds], can submit to [assignment]: its size has to be within the assignment's
     * group restrictions (unless [submitterId] is one of the exceptions), all of its members have to be in the
     * assignment's whitelist, and, in a continuation, it has to be the same group as in the assignment it continues.
     * None of this applies to the assignment's teachers.
     *
     * Used by every submission method: zip uploads check the group of each upload, while git submissions check it
     * both when connecting the repository and when generating a report, since a repository connected before the
     * restrictions were set (or tightened) would otherwise never be checked.
     *
     * @throws InvalidProjectGroupException with the reason why the group can't submit
     */
    fun checkGroup(assignment: Assignment, authorIds: List<String>, submitterId: String, isAuthorizedTeacher: Boolean) {
        if (isAuthorizedTeacher) {
            return
        }

        val restrictions = assignment.projectGroupRestrictions
        if (restrictions != null) {
            val maxGroupSize = restrictions.maxGroupSize ?: 50
            if (authorIds.size !in restrictions.minGroupSize..maxGroupSize &&
                submitterId !in restrictions.exceptionsAsList()) {
                throw InvalidProjectGroupException(i18n.getMessage("student.submit.invalidGroup",
                    arrayOf(restrictions.minGroupSize, maxGroupSize), currentLocale))
            }
        }

        // with a whitelist, every member has to be in it, unless they are exempt from the group restrictions
        if (assigneeRepository.existsByAssignmentId(assignment.id)) {
            val exceptions = restrictions?.exceptionsAsList().orEmpty()
            for (authorId in authorIds) {
                if (authorId !in exceptions &&
                    !assigneeRepository.existsByAssignmentIdAndAuthorUserId(assignment.id, authorId)) {
                    throw InvalidProjectGroupException(i18n.getMessage("student.submit.groupMemberNotInWhitelist",
                        arrayOf(authorId), currentLocale))
                }
            }
        }

        // a continuation is the same project, so it has to be done by the same groups
        if (assignment.isContinuation()) {
            checkContinuationGroup(assignment, authorIds)
        }
    }

    /**
     * Checks that the group of a submission to the continuation [assignment], made by [authorIds], doesn't bring
     * together students who weren't in the same group when submitting to the assignment it continues: every member
     * has to have been in the group of each of the others there. Students can't form new groups, but they can leave
     * one, e.g. to submit individually (if the group restrictions allow it). A student who has nothing there to
     * continue (and so starts from the reference solution) doesn't constrain the group.
     *
     * The exceptions of the group restrictions only exempt students from the group size, not from this: they are
     * inherited from the previous part, where they typically list the students who worked alone, and those students
     * mustn't use them to join someone else's group.
     *
     * @throws InvalidProjectGroupException naming the first student who would be joining students of another group
     */
    private fun checkContinuationGroup(assignment: Assignment, authorIds: List<String>) {
        val group = authorIds.toSet()

        for (authorId in authorIds) {
            val baseSubmission = findBaseSubmission(assignment, authorId) ?: continue
            val previousGroup = baseSubmission.group.authors.map { it.userId }.toSet()
            if (!previousGroup.containsAll(group)) {
                LOG.info("[${authorIds.joinToString("|")}] ${authorId} submitted to ${assignment.baseAssignmentId} " +
                        "in another group (${previousGroup.sorted().joinToString("|")})")
                throw InvalidProjectGroupException(i18n.getMessage("student.submit.continuationGroupChanged",
                    arrayOf(authorId, assignment.baseAssignmentId, previousGroup.sorted().joinToString(", ")),
                    currentLocale))
            }
        }
    }

    /**
     * Searches for the last [Submission] performed in an [Assignment] by a certain user or by a member of the respective
     * [ProjectGroup].
     *
     * @param principal is a [Principal] representing the user whose last submission is being searched
     * @param assignmentId is a String representing the relevant Assignment
     *
     * @return a Submission
     */
    fun getLastSubmission(principal: Principal, assignmentId: String): Submission? {
        val groupsToWhichThisStudentBelongs = projectGroupRepository.getGroupsForAuthor(principal.realName())
        var lastSubmission: Submission? = null
        // TODO: This is ugly - should rethink data model for groups
        for (group in groupsToWhichThisStudentBelongs) {
            val lastSubmissionForThisGroup = submissionRepository
                .findFirstByGroupAndAssignmentIdOrderBySubmissionDateDescStatusDateDesc(group, assignmentId)
            if (lastSubmission == null ||
                (lastSubmissionForThisGroup != null &&
                        lastSubmission.submissionDate.before(lastSubmissionForThisGroup.submissionDate))) {
                lastSubmission = lastSubmissionForThisGroup
            }
        }
        return lastSubmission
    }

    // returns the date when the next submission can be made or null if it's not in cool-off period
    fun calculateCoolOff(lastSubmission: Submission, assignment: Assignment) : LocalDateTime? {
        // Check if cooloff has been temporarily disabled
        if (cooloffOverrideService.isDisabled(assignment.id)) {
            return null
        }

        val lastSubmissionDate = Timestamp(lastSubmission.submissionDate.time).toLocalDateTime()
        val now = LocalDateTime.now(clock)
        val delta = ChronoUnit.MINUTES.between(lastSubmissionDate, now)

        val reportElements = submissionReportRepository.findBySubmissionId(lastSubmission.id)
        val cooloffPeriod =
            if (reportElements.any {
                    (it.reportValue == "NOK" &&
                            (it.reportKey == Indicator.PROJECT_STRUCTURE.code ||
                                    it.reportKey == Indicator.COMPILATION.code)) } ) {
                Math.min(Constants.COOLOFF_FOR_STRUCTURE_OR_COMPILATION, assignment.cooloffPeriod!!)
            } else {
                assignment.cooloffPeriod!!
            }

        if (delta < cooloffPeriod) {
            return lastSubmissionDate.plusMinutes(cooloffPeriod.toLong())
        }

        return null
    }

    fun getProjectAuthors(authorsFile: File) : List<AuthorDetails> {

        // check for AUTHORS.txt file
        if (!authorsFile.existsCaseSensitive()) {
            throw InvalidProjectStructureException(i18n.getMessage("error.authors.missing", null, currentLocale))
        }

        // check the encoding of AUTHORS.txt
        val charset = try { guessCharset(authorsFile.inputStream()) } catch (ie: IOException) { Charset.defaultCharset() }
        if (!charset.equals(Charset.defaultCharset())) {
            LOG.debug("AUTHORS.txt is not in the default charset (${Charset.defaultCharset()}): ${charset}")
        }

        // TODO check that AUTHORS.txt includes the number and name of the students
        val authors = ArrayList<AuthorDetails>()
        val authorIDs = HashSet<String>()
        try {
            authorsFile.readLines(charset = charset)
                .filter { line -> line.isNotBlank() }
                .map { line -> line.split(";") }
                .forEach { parts -> run {

                    if (parts[0].isBlank()) {
                        throw InvalidProjectStructureException(i18n.getMessage("error.authors.number.blank", null, currentLocale))
                    }

                    if (parts[1][0].isDigit() || parts[1].split(" ").size <= 1) {
                        throw InvalidProjectStructureException(i18n.getMessage("error.authors.format.invalid", null, currentLocale))
                    }

                    authors.add(AuthorDetails(parts[1].trim(), parts[0].sanitize()))
                    authorIDs.add(parts[0])
                } }

            // check for duplicate authors
            if (authorIDs.size < authors.size) {
                throw InvalidProjectStructureException(i18n.getMessage("error.authors.duplicates", null, currentLocale))
            }

        } catch (e: Exception) {
            when(e) {
                is InvalidProjectStructureException -> throw  e
                else -> {
                    LOG.debug("Error parsing AUTHORS.txt", e)
                    authors.clear()
                }
            }
        }

        if (authors.isEmpty()) {
            throw InvalidProjectStructureException(i18n.getMessage("error.authors.empty", null, currentLocale))
        } else {
            return authors
        }
    }

    @Throws(IOException::class)
    private fun guessCharset(inputStream: InputStream): Charset {

        val buf = ByteArray(4096)
        val detector = UniversalDetector(null)

        var nread: Int
        while ((inputStream.read(buf).also { nread = it }) > 0 && !detector.isDone) {
            detector.handleData(buf, 0, nread)
        }
        detector.dataEnd()

        if (detector.detectedCharset != null) {
            try {
                return Charset.forName(detector.detectedCharset)
            } catch (e: UnsupportedCharsetException) {
                LOG.warn("Unsupported Charset: ${e.charsetName}. Falling back to default")
                return Charset.defaultCharset()
            }
        }

        return Charset.defaultCharset()
    }

    /**
     * Builds [submission] again with the assignment files as they are now (e.g. after the teacher fixed or added
     * tests), instead of the ones it was originally built with.
     *
     * The original submission is preserved: the rebuild is a new [Submission], a clone of the original one, so that
     * both results remain available.
     *
     * The build itself runs asynchronously, so this must not be called inside a transaction: the build could start
     * before the new submission is committed, and then it wouldn't find it.
     *
     * @param submission is the [Submission] to rebuild
     * @param assignment is the [Assignment] that [submission] belongs to
     * @param principal is a [Principal] representing the teacher that requested the rebuild
     *
     * @return the new [Submission] that holds the result of the rebuild
     */
    fun rebuildFull(submission: Submission, assignment: Assignment, principal: Principal): Submission {

        LOG.info("Rebuilding full ${submission.id}")

        val rebuiltSubmission = Submission(submissionId = submission.submissionId,
                gitSubmissionId = submission.gitSubmissionId,
                submissionDate = submission.submissionDate,
                submitterUserId = submission.submitterUserId,
                assignmentId = submission.assignmentId,
                assignmentGitHash = submission.assignmentGitHash,
                submissionFolder = submission.submissionFolder,
                status = SubmissionStatus.SUBMITTED_FOR_REBUILD.code,
                statusDate = Date())
        rebuiltSubmission.group = submission.group

        val projectFolder = getOriginalProjectFolder(rebuiltSubmission)
        val authors = getProjectAuthors(File(projectFolder, "AUTHORS.txt"))

        saveSubmissionAndUpdateAssignmentMetrics(rebuiltSubmission)
        buildSubmission(projectFolder, assignment, authors.joinToString(separator = "|"), rebuiltSubmission,
                asyncExecutor, teacherRebuild = true, principal = principal)

        return rebuiltSubmission
    }

    /**
     * Builds and tests a [Submission].
     *
     * @property projectFolder is a File
     * @property assignment is the [Assignment] for which the submission is being made
     * @property authorsStr is a String
     * @property submission is a Submission
     * @property asyncExecutor is an Executor
     * @property teacherRebuid is a Boolean, indicating if this "build" is being requested by a teacher
     * @property principal is a [Principal] representing the user making the request
     */
    fun buildSubmission(projectFolder: File, assignment: Assignment,
                        authorsStr: String,
                        submission: Submission,
                        asyncExecutor: Executor,
                        teacherRebuild: Boolean = false,
                        principal: Principal?) {
        val projectStructureErrors = checkProjectStructure(projectFolder, assignment)
        if (!projectStructureErrors.isEmpty()) {
            LOG.info("[${authorsStr}] Project Structure NOK")
            submissionReportRepository.save(SubmissionReport(submissionId = submission.id,
                reportKey = Indicator.PROJECT_STRUCTURE.code, reportValue = "NOK"))
            submission.structureErrors = projectStructureErrors.joinToString(separator = ";")
            submission.setStatus(SubmissionStatus.VALIDATED)
            submissionRepository.save(submission)
        } else {
            LOG.info("[${authorsStr}] Project Structure OK")
            submissionReportRepository.save(SubmissionReport(submissionId = submission.id,
                reportKey = Indicator.PROJECT_STRUCTURE.code, reportValue = "OK"))

            val mavenizedProjectFolder = mavenize(projectFolder, submission, assignment, teacherRebuild)
            LOG.info("[${authorsStr}] Mavenized to folder ${mavenizedProjectFolder}")

            if (asyncExecutor is ThreadPoolTaskScheduler) {
                LOG.debug("asyncExecutor.activeCount = ${asyncExecutor.activeCount}")
            }

            if (teacherRebuild) {
                submission.setStatus(SubmissionStatus.REBUILDING, dontUpdateStatusDate = true)
                submissionRepository.save(submission)

                rebuildStatusRepository.deleteBySubmissionId(submission.id)
                rebuildStatusRepository.save(RebuildStatus(submission = submission))
            }

            buildWorker.checkProject(mavenizedProjectFolder, authorsStr, submission, rebuildByTeacher = teacherRebuild,
                principalName = principal?.name)
        }
    }

    private fun checkCompactProjectStructure(projectFolder: File, assignment: Assignment): List<String> {
        val erros = ArrayList<String>()
        if (!File(projectFolder, "src").existsCaseSensitive()) {
            erros.add(i18n.getMessage("error.compact.missing.src", null, currentLocale))
        }

        val packageName = assignment.packageName.orEmpty().replace(".","/")

        if (!File(projectFolder, "src/${packageName}").existsCaseSensitive()) {
            erros.add(i18n.getMessage("error.compact.missing.package", arrayOf(packageName), currentLocale))
        }

        val mainFile = if (assignment.language == Language.JAVA) "Main.java" else "Main.kt"
        if (!File(projectFolder, "src/${packageName}/${mainFile}").existsCaseSensitive()) {
            erros.add(i18n.getMessage("error.compact.missing.main", arrayOf(mainFile, packageName), currentLocale))
        }

        if (File(projectFolder, "src")
                .walkTopDown()
                .find { it.name.startsWith("TestTeacher") } != null) {
            erros.add(i18n.getMessage("error.structure.testteacher.forbidden", null, currentLocale))
        }

        val readme = File(projectFolder, "README.md")
        if (readme.exists() && !readme.isFile) {
            erros.add(i18n.getMessage("error.structure.readme.not.file", null, currentLocale))
        }

        if (File(projectFolder, "src")
                .walkTopDown()
                .filter { it.extension in listOf("java", "kt") }
                .filter { !it.name.startsWith("Test") }
                .any { containsSearchString(it, "org.junit") }) {
            erros.add(i18n.getMessage("error.structure.test.naming", null, currentLocale))
        }

        erros.addAll(checkJavaFilesInKotlinAssignment(projectFolder, assignment))

        return erros
    }

    /**
     * Checks if a submission for a Kotlin [Assignment] contains java files.
     *
     * Maven runs the java compiler before the Kotlin compiler, so a java file that uses the student's Kotlin code
     * aborts the build before it even reaches the Kotlin compilation, resulting in a report that the student is
     * not able to understand. Since java files are never part of the solution for a Kotlin assignment, they are
     * rejected here, with an explicit message.
     *
     * @param projectFolder is a File
     * @param assignment is the [Assignment] that the submission targets
     *
     * @return a List of String with the error message, if any java file was found
     */
    private fun checkJavaFilesInKotlinAssignment(projectFolder: File, assignment: Assignment): List<String> {

        if (assignment.language != Language.KOTLIN) {
            return emptyList()
        }

        val javaFiles = File(projectFolder, "src")
                .walkTopDown()
                .filter { it.isFile && it.extension == "java" }
                .map { it.relativeTo(projectFolder).path }
                .sorted()
                .toList()

        if (javaFiles.isEmpty()) {
            return emptyList()
        }

        return listOf(i18n.getMessage("error.structure.java.files.in.kotlin.assignment",
                arrayOf(javaFiles.joinToString(", ")), currentLocale))
    }

    private fun checkMavenProjectStructure(projectFolder: File, assignment: Assignment): List<String> {
        val erros = ArrayList<String>()

        // Check for pom.xml
        if (!File(projectFolder, "pom.xml").exists()) {
            erros.add(i18n.getMessage("error.maven.missing.pom", null, currentLocale))
            return erros  // Cannot proceed without pom.xml
        }

        val folder = if (assignment.language == Language.JAVA) "java" else "kotlin"

        // Check for src/main/{java|kotlin}
        if (!File(projectFolder, "src/main/$folder").existsCaseSensitive()) {
            erros.add(i18n.getMessage("error.maven.missing.src.main", arrayOf(folder), currentLocale))
        }

        val packageName = assignment.packageName.orEmpty().replace(".", "/")

        // Check for package structure
        if (!File(projectFolder, "src/main/$folder/$packageName").existsCaseSensitive()) {
            erros.add(i18n.getMessage("error.maven.missing.package", arrayOf(folder, packageName), currentLocale))
        }

        // Check for TestTeacher* files (security check)
        if (File(projectFolder, "src")
                .walkTopDown()
                .find { it.name.startsWith("TestTeacher") } != null) {
            erros.add(i18n.getMessage("error.structure.testteacher.forbidden", null, currentLocale))
        }

        // Check README is a file, not directory
        val readme = File(projectFolder, "README.md")
        if (readme.exists() && !readme.isFile) {
            erros.add(i18n.getMessage("error.structure.readme.not.file", null, currentLocale))
        }

        // Check that all test classes are in src/test, not src/main
        if (File(projectFolder, "src/main")
                .walkTopDown()
                .filter { it.extension in listOf("java", "kt") }
                .any { it.name.startsWith("Test") }) {
            erros.add(i18n.getMessage("error.maven.tests.in.main", arrayOf(folder), currentLocale))
        }

        erros.addAll(checkJavaFilesInKotlinAssignment(projectFolder, assignment))

        return erros
    }

    private fun checkProjectStructure(projectFolder: File, assignment: Assignment): List<String> {
        val errors = when (assignment.submissionStructure) {
            SubmissionStructure.COMPACT -> checkCompactProjectStructure(projectFolder, assignment)
            SubmissionStructure.MAVEN -> {
                val structureErrors = checkMavenProjectStructure(projectFolder, assignment).toMutableList()

                // Only validate POM if structure validation passes
                if (structureErrors.isEmpty()) {
                    val studentPom = File(projectFolder, "pom.xml")
                    val teacherPom = assignmentTeacherFiles.getTeacherPomFile(assignment)

                    val pomValidation = pomValidator.validateStudentPom(studentPom, teacherPom,
                                                                         assignment.acceptsStudentTests)
                    if (!pomValidation.isValid) {
                        structureErrors.addAll(pomValidation.errors)
                    }
                }
                structureErrors
            }
        }

        return errors
    }

    /**
     * Mavenizes a compact-structure submission (src/<package>/) to Maven structure (src/main/{java|kotlin}/).
     */
    private fun mavenizeCompactStructure(projectFolder: File, mavenizedProjectFolder: File, assignment: Assignment,
                                          teacherFilesFolder: File? = null) {
        val folder = if (assignment.language == Language.JAVA) "java" else "kotlin"

        // Copy student source files from src/ to src/main/{java|kotlin}/
        FileUtils.copyDirectory(File(projectFolder, "src"), File(mavenizedProjectFolder, "src/main/$folder")) {
            it.isDirectory || (it.isFile() && !it.name.startsWith("Test")) // exclude TestXXX classes
        }

        // Copy student test files if accepted
        if (assignment.acceptsStudentTests) {
            FileUtils.copyDirectory(File(projectFolder, "src"), File(mavenizedProjectFolder, "src/test/$folder")) {
                it.isDirectory || (it.isFile() && it.name.startsWith("Test")) // include TestXXX classes
            }
        }

        // Copy test-files folder
        val testFilesFolder = File(projectFolder, "test-files")
        if (testFilesFolder.exists()) {
            FileUtils.copyDirectory(testFilesFolder, File(mavenizedProjectFolder, "test-files"))
        }

        // Copy AUTHORS.txt
        FileUtils.copyFile(File(projectFolder, "AUTHORS.txt"), File(mavenizedProjectFolder, "AUTHORS.txt"))

        // Copy teacher files (includes pom.xml, teacher tests)
        assignmentTeacherFiles.copyTeacherFilesTo(assignment, mavenizedProjectFolder, teacherFilesFolder)

        // Copy student README if exists (overwrites teacher's)
        if (File(projectFolder, "README.md").exists()) {
            FileUtils.copyFile(File(projectFolder, "README.md"), File(mavenizedProjectFolder, "README.md"))
        } else if (File(projectFolder, "README.txt").exists()) {
            FileUtils.copyFile(File(projectFolder, "README.txt"), File(mavenizedProjectFolder, "README.txt"))
        }

        // Copy student images
        projectFolder.listFiles { file -> file.extension in listOf("png", "jpg", "jpeg", "gif") }
            ?.forEach { FileUtils.copyFile(it, File(mavenizedProjectFolder, it.name)) }
    }

    /**
     * Mavenizes a Maven-structure submission (src/main/{java|kotlin}/) by copying files to mavenized folder.
     */
    private fun mavenizeMavenStructure(projectFolder: File, mavenizedProjectFolder: File, assignment: Assignment,
                                        teacherFilesFolder: File? = null) {
        val folder = if (assignment.language == Language.JAVA) "java" else "kotlin"

        // Copy student source files (already in src/main/{java|kotlin}/)
        FileUtils.copyDirectory(File(projectFolder, "src/main/$folder"),
                               File(mavenizedProjectFolder, "src/main/$folder")) {
            it.isDirectory || (it.isFile() && !it.name.startsWith("Test"))
        }

        // Copy student test files if accepted (already in src/test/{java|kotlin}/)
        if (assignment.acceptsStudentTests) {
            val studentTestDir = File(projectFolder, "src/test/$folder")
            if (studentTestDir.exists()) {
                FileUtils.copyDirectory(studentTestDir,
                                       File(mavenizedProjectFolder, "src/test/$folder")) {
                    it.isDirectory || (it.isFile() && it.name.startsWith("Test"))
                }
            }
        }

        // Copy main resources folder if exists (Maven standard: src/main/resources)
        val mainResourcesFolder = File(projectFolder, "src/main/resources")
        if (mainResourcesFolder.exists()) {
            FileUtils.copyDirectory(mainResourcesFolder, File(mavenizedProjectFolder, "src/main/resources"))
        }

        // Copy test resources folder if exists (Maven standard: src/test/resources)
        val testResourcesFolder = File(projectFolder, "src/test/resources")
        if (testResourcesFolder.exists()) {
            FileUtils.copyDirectory(testResourcesFolder, File(mavenizedProjectFolder, "src/test/resources"))
        }

        // Copy AUTHORS.txt
        FileUtils.copyFile(File(projectFolder, "AUTHORS.txt"), File(mavenizedProjectFolder, "AUTHORS.txt"))

        // Copy teacher files (includes teacher's pom.xml and teacher tests)
        // NOTE: Teacher pom.xml is used since student's was validated to match
        assignmentTeacherFiles.copyTeacherFilesTo(assignment, mavenizedProjectFolder, teacherFilesFolder)

        // Copy student README if exists (overwrites teacher's)
        if (File(projectFolder, "README.md").exists()) {
            FileUtils.copyFile(File(projectFolder, "README.md"), File(mavenizedProjectFolder, "README.md"))
        } else if (File(projectFolder, "README.txt").exists()) {
            FileUtils.copyFile(File(projectFolder, "README.txt"), File(mavenizedProjectFolder, "README.txt"))
        }

        // Copy student images
        projectFolder.listFiles { file -> file.extension in listOf("png", "jpg", "jpeg", "gif") }
            ?.forEach { FileUtils.copyFile(it, File(mavenizedProjectFolder, it.name)) }
    }

    /**
     * Transforms a student's submission/code from its original structure to a structure that respects Maven's
     * expected format.
     * @param projectFolder is a file
     * @param submission is a Submission
     * @param teacherRebuild is a Boolean
     * @return File
     */
    private fun mavenize(projectFolder: File, submission: Submission, assignment: Assignment, teacherRebuild: Boolean = false): File {
        val mavenizedProjectFolder = assignmentTeacherFiles.getProjectFolderAsFile(submission, teacherRebuild)
        mavenizedProjectFolder.deleteRecursively()

        val teacherFilesFolder = evaluationTeacherFilesFolder(assignment, submission)

        when (assignment.submissionStructure) {
            SubmissionStructure.COMPACT -> mavenizeCompactStructure(projectFolder, mavenizedProjectFolder, assignment, teacherFilesFolder)
            SubmissionStructure.MAVEN -> mavenizeMavenStructure(projectFolder, mavenizedProjectFolder, assignment, teacherFilesFolder)
        }

        // Finally remove the original project folder (the zip file is still kept)
        // On Windows, Maven locks files preventing deletion, so skip cleanup
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        if (!isWindows && submission.gitSubmissionId == null && deleteOriginalProjectFolder) {  // don't delete git submissions
            FileUtils.deleteDirectory(projectFolder)
        }

        return mavenizedProjectFolder
    }

    /**
     * The folder holding the teacher files that [submission] must be evaluated with, or null to use the
     * assignment's own files.
     *
     * Only the first phase of a defense assignment gets an override. A checkpoint is just the code the group sent
     * to the linked project assignment, so it is evaluated with *that* assignment's tests: the defense's own tests
     * would fail on unchanged code and, worse, would tell the students what the defense is about before it starts.
     */
    private fun evaluationTeacherFilesFolder(assignment: Assignment, submission: Submission): File? {
        val baseAssignmentId = assignment.baseAssignmentId
        if (baseAssignmentId == null || !submission.defenseCheckpoint) {
            return null
        }

        val baseAssignment = assignmentRepository.findById(baseAssignmentId).orElse(null)
        if (baseAssignment == null) {
            LOG.warn("Assignment ${assignment.id} is a defense of ${baseAssignmentId}, which doesn't exist. " +
                    "Evaluating with its own teacher files")
            return null
        }

        return File(dropProjectProperties.assignments.rootLocation, baseAssignment.gitRepositoryFolder)
    }

    /**
     * Mavenizes [projectFolder] into [mavenizedProjectFolder] using the teacher files found in
     * [teacherFilesFolder], instead of the assignment's live/current teacher files and instead of the
     * cached mavenized folder normally associated with a submission.
     *
     * Used to rebuild, on-demand, a faithful historical copy of a submission that isn't the group's
     * last one, since the shared cached mavenized folder always reflects the most recently built commit.
     */
    fun mavenizeForDownload(projectFolder: File, mavenizedProjectFolder: File, assignment: Assignment,
                            teacherFilesFolder: File) {
        when (assignment.submissionStructure) {
            SubmissionStructure.COMPACT -> mavenizeCompactStructure(projectFolder, mavenizedProjectFolder, assignment, teacherFilesFolder)
            SubmissionStructure.MAVEN -> mavenizeMavenStructure(projectFolder, mavenizedProjectFolder, assignment, teacherFilesFolder)
        }
    }

    /**
     * Deletes the mavenized folders that are no longer needed for [assignmentId], that is, the ones belonging to
     * non-final submissions of groups that already have a submission marked as final. Groups without a final
     * submission are left untouched, so that every group always keeps at least one submission whose code can
     * still be inspected and downloaded.
     *
     * Note that several submissions may map to the same mavenized folder (for example, a rebuild that hasn't
     * completed yet still points to the original submission's folder), so a folder is only deleted if no
     * surviving submission points to it.
     *
     * @param assignmentId is a String identifying the assignment to cleanup
     * @return the number of folders that were effectively deleted
     */
    fun deleteMavenizedFoldersOfNonFinalSubmissions(assignmentId: String): Int {

        val submissions = submissionRepository.findByAssignmentId(assignmentId)
        val groupsWithFinalSubmission = submissions.filter { it.markedAsFinal }.mapTo(HashSet()) { it.group.id }

        val (disposable, toKeep) = submissions.partition {
            !it.markedAsFinal && it.group.id in groupsWithFinalSubmission
        }

        val foldersToKeep = toKeep.mapTo(HashSet()) { mavenizedFolderOf(it) }
        val foldersToDelete = disposable.mapTo(HashSet()) { mavenizedFolderOf(it) } - foldersToKeep

        var deletedCount = 0
        for (mavenizedProjectFolder in foldersToDelete) {
            if (!mavenizedProjectFolder.exists()) {
                continue
            }
            if (mavenizedProjectFolder.deleteRecursively()) {
                deletedCount++
                LOG.info("Removed mavenized project folder: ${mavenizedProjectFolder}")
            } else {
                LOG.warn("Error removing mavenized project folder: ${mavenizedProjectFolder}")
            }
        }

        return deletedCount
    }

    private fun mavenizedFolderOf(submission: Submission) =
        assignmentTeacherFiles.getProjectFolderAsFile(submission,
            submission.getStatus() == SubmissionStatus.VALIDATED_REBUILT)

    /**
     * Runs [block] on the code of [submission] exactly as the student submitted it.
     *
     * For an upload, that is its original project folder. For a git submission, the group's repository on disk always
     * reflects its last pull, which may have happened after [submission] was made (e.g. a student who went on pushing
     * after the due date), so the repository is checked out at the commit of [submission] into a temporary folder.
     * That folder has no git metadata, so that it doesn't carry any commits beyond the submitted one, and it is removed
     * as soon as [block] returns.
     *
     * For example, to count the lines of a submission's main file:
     *
     * ```
     * val lines: Int = withSubmittedCode(submission) { codeFolder ->
     *     File(codeFolder, "src/Main.java").readLines().size
     * }
     * ```
     *
     * [block] receives the folder with the code and whatever it returns (here, the number of lines) is what
     * withSubmittedCode returns. The folder must not be used after [block] returns, because it may no longer exist.
     */
    fun <T> withSubmittedCode(submission: Submission, block: (File) -> T): T {
        val gitSubmissionId = submission.gitSubmissionId ?: return block(getOriginalProjectFolder(submission))

        val gitSubmission = gitSubmissionRepository.findById(gitSubmissionId).orElse(null)
            ?: throw IllegalArgumentException("git submission ${gitSubmissionId} is not registered")
        val repositoryFolder = File(dropProjectProperties.storage.gitLocation, gitSubmission.getFolderRelativeToStorageRoot())
        val commitHash = submissionGitInfoRepository.getBySubmissionId(submission.id)?.gitCommitHash
        if (commitHash == null) {
            LOG.warn("Submission ${submission.id} has no commit registered, so its code is the last one pulled")
        }

        val checkoutFolder = gitClient.cloneRepositoryAtCommit(repositoryFolder, commitHash)
        try {
            FileUtils.deleteDirectory(File(checkoutFolder, ".git"))
            return block(checkoutFolder)
        } finally {
            FileUtils.deleteQuietly(checkoutFolder)
        }
    }

    fun getOriginalProjectFolder(submission: Submission): File {
        val projectFolder =
            if (submission.submissionId != null) {  // submission through upload

                val projectFolder = storageService.retrieveProjectFolder(submission)
                    ?: throw IllegalArgumentException("projectFolder for ${submission.submissionId} doesn't exist")

                LOG.info("Retrieved project folder: ${projectFolder.absolutePath}")

                if (!projectFolder.exists()) {
                    // let's check if there is a zip file with this project
                    val projectZipFile = File("${projectFolder.absolutePath}.zip")
                    if (projectZipFile.exists()) {
                        zipService.unzip(Paths.get(projectZipFile.path), projectFolder.name)
                    }
                }

                projectFolder

            } else if (submission.gitSubmissionId != null) {   // submission through git
                val gitSubmissionId = submission.gitSubmissionId ?: throw RuntimeException("Not possible")
                val gitSubmission = gitSubmissionRepository.findById(gitSubmissionId).orElse(null) ?:
                throw UploadController.SubmissionNotFoundException(submission.gitSubmissionId!!)

                File(dropProjectProperties.storage.gitLocation, gitSubmission.getFolderRelativeToStorageRoot())

            } else {
                throw IllegalStateException("submission ${submission.id} has both submissionId and gitSubmissionId equal to null")
            }
        return projectFolder
    }

    fun fillIndicatorsFor(submissions: List<Submission>) {
        for (submission in submissions) {
            val assignment = assignmentRepository.findById(submission.assignmentId)
                .orElseThrow { EntityNotFoundException("Assignment ${submission.assignmentId} not found") }
            submission.reportElements = submissionReportRepository.findBySubmissionId(submission.id)
            submission.overdue = assignment.overdue(submission)
            submission.buildReport?.let {
                    buildReportDB ->
                val mavenizedProjectFolder = assignmentTeacherFiles.getProjectFolderAsFile(submission,
                    submission.getStatus() == SubmissionStatus.VALIDATED_REBUILT)
                val buildReport = buildReportBuilder.build(buildReportDB.buildReport.split("\n"),
                    mavenizedProjectFolder.absolutePath, assignment, submission)
                submission.ellapsed = buildReport.elapsedTimeJUnit()
                submission.teacherTests = buildReport.junitSummaryAsObject()
            }
        }
    }

    // fast way of checking if a file contains a string without having to read the whole file into memory
    private fun containsSearchString(file: File, searchString: String): Boolean {
        return file.useLines { lines ->
            lines.any { it.contains(searchString) }
        }
    }

    /**
     * This method should be used instead of submissionRepository.save(submission) because it not only
     * saves the submission but also updates metrics in the assignment
     */
    fun saveSubmissionAndUpdateAssignmentMetrics(submission: Submission): Submission {

        val isNewSubmission = submission.id == 0L

        val savedSubmission = submissionRepository.save(submission)

        // only update assignment metrics if it is a new submission of if it was deleted
        if (isNewSubmission || submission.getStatus() != SubmissionStatus.DELETED) {
            val assignment = assignmentRepository.getReferenceById(submission.assignmentId)

            if (submission.getStatus() != SubmissionStatus.DELETED) {
                assignment.numSubmissions++
            } else {
                assignment.numSubmissions--
            }
            assignment.lastSubmissionDate = savedSubmission.submissionDate
            assignment.numUniqueSubmitters = submissionRepository.findUniqueSubmittersByAssignmentId(assignment.id).toInt()
            assignmentRepository.save(assignment)
        }

        return savedSubmission
    }

    /**
     * Aborts a [Submission] if it's still pending (SUBMITTED, SUBMITTED_FOR_REBUILD or REBUILDING), setting its
     * status to ABORTED_BY_TIMEOUT and clearing any [RebuildStatus] tracking row. If it has already reached a
     * terminal status (e.g. the background validation finished in the meantime), this is a no-op, so a stale
     * "Abort" click doesn't clobber an already-completed result.
     *
     * @param submission is the [Submission] to abort
     */
    fun abortSubmission(submission: Submission) {
        val pendingStatuses = listOf(SubmissionStatus.SUBMITTED, SubmissionStatus.SUBMITTED_FOR_REBUILD, SubmissionStatus.REBUILDING)
        if (submission.getStatus() in pendingStatuses) {
            submission.setStatus(SubmissionStatus.ABORTED_BY_TIMEOUT)
            submissionRepository.save(submission)
            rebuildStatusRepository.deleteBySubmissionId(submission.id)
        }
    }
}

/**
 * The [Assignment] properties that determine how a submission is evaluated, that is, the ones whose value is frozen
 * into the [org.dropproject.dao.SubmissionReport] indicators when the submission is built. If any of these changes,
 * the submissions that were already evaluated no longer reflect the assignment's configuration and must be rebuilt
 * for the new value to be applied.
 *
 * Properties that are re-evaluated everytime a build report is rendered (e.g. mandatoryTestsSuffix or
 * hiddenTestsVisibility) don't belong here, since those don't require a rebuild.
 */
data class SubmissionEvaluationInputs(
    val packageName: String?,
    val language: Language,
    val submissionStructure: SubmissionStructure,
    val acceptsStudentTests: Boolean,
    val minStudentTests: Int?,
    val calculateStudentTestsCoverage: Boolean,
    val maxMemoryMb: Int?
) {
    companion object {
        fun from(assignment: Assignment) = SubmissionEvaluationInputs(
            packageName = assignment.packageName,
            language = assignment.language,
            submissionStructure = assignment.submissionStructure,
            acceptsStudentTests = assignment.acceptsStudentTests,
            minStudentTests = assignment.minStudentTests,
            calculateStudentTestsCoverage = assignment.calculateStudentTestsCoverage,
            maxMemoryMb = assignment.maxMemoryMb
        )
    }
}
