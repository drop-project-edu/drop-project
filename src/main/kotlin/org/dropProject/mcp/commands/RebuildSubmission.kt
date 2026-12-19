/*-
 * ========================LICENSE_START=================================
 * DropProject
 * %%
 * Copyright (C) 2019 - 2025 Pedro Alves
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
package org.dropproject.mcp.commands

import org.dropproject.dao.SubmissionStatus
import org.dropproject.mcp.data.McpContent
import org.dropproject.mcp.data.McpTool
import org.dropproject.mcp.data.McpToolCallResult
import org.dropproject.mcp.services.McpService
import java.security.Principal

/**
 * Command to fully rebuild a submission, i.e. to build it again with the assignment files as they are now, the same
 * as the "Rebuild (full)" button of the build report.
 *
 * It's what a teacher uses after fixing or adding tests to an assignment, to apply them to submissions that were
 * already evaluated. The original submission is kept as it is: the rebuild is a new submission.
 *
 * @property submissionId The ID of the submission to rebuild
 */
data class RebuildSubmission(val submissionId: Long) : ToolCommand {

    // the build goes on after the command returns, and needs the new submission to be committed before it starts
    override val runsAsynchronously: Boolean
        get() = true

    override fun handle(service: McpService, principal: Principal): McpToolCallResult {

        service.requireTeacher("rebuild submissions")

        val submission = service.submissionRepository.findById(submissionId).orElseThrow {
            IllegalArgumentException("Submission with ID $submissionId not found")
        }
        val assignment = service.getAuthorizedAssignment(submission.assignmentId, principal)

        if (submission.getStatus() == SubmissionStatus.DELETED) {
            return McpToolCallResult(
                content = listOf(McpContent(type = "text",
                    text = "Submission $submissionId was deleted, so it can't be rebuilt.")),
                isError = true
            )
        }

        val rebuiltSubmission = service.submissionService.rebuildFull(submission, assignment, principal)

        // the build may have already finished (e.g. if the project structure is invalid), so read its status again
        val status = service.submissionRepository.findById(rebuiltSubmission.id)
            .map { it.getStatus() }
            .orElse(rebuiltSubmission.getStatus())
        val finished = status !in listOf(SubmissionStatus.SUBMITTED, SubmissionStatus.SUBMITTED_FOR_REBUILD,
            SubmissionStatus.REBUILDING)

        val text = buildString {
            appendLine("# Submission $submissionId was rebuilt as submission ${rebuiltSubmission.id}")
            appendLine()
            appendLine("The rebuild uses the files of assignment '${assignment.id}' as they are now" +
                    (assignment.gitCurrentHash?.let { " (commit $it)" } ?: "") +
                    ". Submission $submissionId is kept unchanged.")
            appendLine()
            appendLine("**Status:** ${status.description}")
            appendLine()
            if (finished) {
                appendLine("Call get_submission_info with submissionId ${rebuiltSubmission.id} to see the results.")
            } else {
                appendLine("The build is still running. Call get_submission_info with submissionId " +
                        "${rebuiltSubmission.id} in a while to see the results.")
            }
        }

        return McpToolCallResult(content = listOf(McpContent(type = "text", text = text)))
    }

    companion object {

        /**
         * Get the MCP tool metadata for this command.
         *
         * @return The McpTool metadata
         */
        fun toMcpTool(): McpTool {
            return McpTool(
                name = "rebuild_submission",
                description = "Fully rebuild a submission: build and test it again with the assignment files " +
                        "(e.g. the teacher's tests) as they are now, instead of the ones it was originally built " +
                        "with. Use it after changing an assignment's tests, to apply them to submissions that were " +
                        "already evaluated. The original submission is kept unchanged: the rebuild becomes a new " +
                        "submission, whose ID is returned. The build runs in the background, so use " +
                        "get_submission_info on the new submission to see its results. Only the owner of the " +
                        "assignment and the teachers authorized on it can use this tool.",
                inputSchema = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "submissionId" to mapOf(
                            "type" to "number",
                            "description" to "The numeric ID of the submission to rebuild"
                        )
                    ),
                    "required" to listOf("submissionId")
                )
            )
        }

        /**
         * Factory method to create RebuildSubmission from arguments map.
         *
         * @param arguments Map containing the submissionId
         * @return RebuildSubmission instance
         * @throws IllegalArgumentException if submissionId is missing or invalid
         */
        fun from(arguments: Map<String, Any>): RebuildSubmission {
            val submissionId = (arguments["submissionId"] as? Number)?.toLong()
                ?: throw IllegalArgumentException("submissionId is required and must be a number")
            return RebuildSubmission(submissionId)
        }
    }
}
