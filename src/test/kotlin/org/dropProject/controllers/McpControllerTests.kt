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
package org.dropproject.controllers

import org.dropproject.AssignmentFixtures
import org.dropproject.FakeClock
import org.dropproject.SubmissionFixtures
import org.dropproject.TestUsers.STUDENT_1
import org.junit.jupiter.api.Tag
import org.dropproject.DropProjectIntegrationTest
import org.dropproject.config.DropProjectProperties
import org.dropproject.dao.Assignment
import org.dropproject.dao.AssignmentACL
import org.dropproject.dao.BaseAssignmentKind
import org.dropproject.dao.ProjectGroupRestrictions
import org.dropproject.dao.Author
import org.dropproject.dao.ProjectGroup
import org.dropproject.dao.Submission
import org.dropproject.dao.SubmissionStatus
import org.dropproject.forms.SubmissionMethod
import org.dropproject.dao.Language
import org.dropproject.repository.AssigneeRepository
import org.dropproject.repository.AssignmentACLRepository
import org.dropproject.repository.AssignmentRepository
import org.dropproject.repository.AuthorRepository
import org.dropproject.repository.ProjectGroupRepository
import org.dropproject.repository.ProjectGroupRestrictionsRepository
import org.dropproject.repository.SubmissionRepository
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.userdetails.User
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import java.time.LocalDateTime
import java.io.File
import java.util.Date

@DropProjectIntegrationTest
@Tag("integration")
class McpControllerTests: ApiTestSupport {

    @Autowired
    lateinit var assignmentFixtures: AssignmentFixtures

    @Autowired
    lateinit var mvc: MockMvc

    @Autowired
    lateinit var assignmentRepository: AssignmentRepository

    @Autowired
    lateinit var submissionFixtures: SubmissionFixtures

    @Autowired
    lateinit var authorRepository: AuthorRepository

    @Autowired
    lateinit var projectGroupRepository: ProjectGroupRepository

    @Autowired
    lateinit var submissionRepository: SubmissionRepository

    @Autowired
    lateinit var assigneeRepository: AssigneeRepository

    @Autowired
    lateinit var assignmentACLRepository: AssignmentACLRepository

    @Autowired
    lateinit var dropProjectProperties: DropProjectProperties

    @Autowired
    lateinit var fakeClock: FakeClock

    @Autowired
    lateinit var projectGroupRestrictionsRepository: ProjectGroupRestrictionsRepository

    private fun getBearerToken(username: String, role: String = "ROLE_TEACHER"): String {
        // Generate personal token for user and use it directly as Bearer token
        val personalToken = generateToken(username, mutableListOf(SimpleGrantedAuthority(role)), mvc)
        return "Bearer $personalToken"
    }

    @BeforeEach
    fun setup() {
        // Create test assignments
        assignmentFixtures.createDefaultAssignment(id = "testMcpAssignment", name = "Test MCP Assignment",
            packageName = "org.dropProject.samples.testAssignment")

        // create initial assignments
        assignmentFixtures.createDefaultAssignment()
    }

    @Test
    fun `try to initialize without a bearer token`() {
        // McpBearerTokenFilter lets the unauthenticated requests through, so this is reported by the entry point of
        // the chain. it must be a 401, telling the client to authenticate, and not the default empty 403
        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"jsonrpc": "2.0", "id": "init-1", "method": "initialize"}""")
        )
            .andExpect(status().isUnauthorized)
            .andExpect(header().string("WWW-Authenticate", "Bearer"))
            .andExpect(content().json("""{"error":"Token Authentication failed"}"""))
    }

    @Test
    fun `try to initialize with an invalid bearer token`() {
        mvc.perform(
            post("/mcp/")
                .header("Authorization", "Bearer thisIsNotAToken")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"jsonrpc": "2.0", "id": "init-1", "method": "initialize"}""")
        )
            .andExpect(status().isUnauthorized)
            .andExpect(content().json("""{"error":"Token Authentication failed"}"""))
    }

    @Test
    fun `mcp initialize`() {
        val authHeader = getBearerToken("teacher1")
        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "init-1",
                "method": "initialize"
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .header("Authorization", authHeader)
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"name\":\"DropProject\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"protocolVersion\":\"2024-11-05\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"version\":\"1.0.0\"")))
            // the instructions tell the client the order of the steps that create an assignment, which it can't
            // infer from the tools alone
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"instructions\":")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("read-only deploy key")))
    }

    @Test
    fun `mcp tools list`() {
        val authHeader = getBearerToken("teacher1")
        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-1",
                "method": "tools/list"
            }
        """.trimIndent()

        val expectedResponse = """
            {
                "jsonrpc": "2.0",
                "id": "test-1",
                "result": {
                    "tools": [
                        {
                            "name": "get_assignment_info",
                            "description": "Get comprehensive information about a programming assignment in Drop Project, including instructions, requirements, due dates, submission methods, and grading criteria. Only available to the owner of the assignment and to the teachers it was shared with. The assignment's settings are listed with the names of the create_assignment arguments that set them, so that an assignment can be recreated from them, e.g. for a new edition of the same course.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "assignmentId": {
                                        "type": "string",
                                        "description": "The ID of the assignment to retrieve"
                                    }
                                },
                                "required": ["assignmentId"]
                            }
                        },
                        {
                            "name": "get_assignment_submissions",
                            "description": "List the latest submission of every group that submitted to an assignment, with the date, the status, how many teacher tests it passes and, for defense assignments, how many lines it changed relative to the submission being defended. Also reports which of the assignment's assignees have not submitted at all. Useful to see how a whole class did on an assignment, a mini-test or a defense, without looking up each student one by one. Only available to the owner of the assignment and to the teachers it was shared with.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "assignmentId": {
                                        "type": "string",
                                        "description": "The ID of the assignment whose submissions are to be listed"
                                    }
                                },
                                "required": ["assignmentId"]
                            }
                        },
                        {
                            "name": "search_assignments",
                            "description": "Search Drop Project assignments by name, ID, or programming language tags. Returns matching assignments with basic metadata. Useful for finding relevant assignments or exploring available coursework. Only lists the assignments the teacher owns or that were shared with them.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "query": {
                                        "type": "string",
                                        "description": "Search query to match assignment names, IDs, or tags"
                                    }
                                },
                                "required": ["query"]
                            }
                        },
                        {
                            "name": "search_student",
                            "description": "Search for students by student ID, name or GitHub username (partial matching) and retrieve their complete submission history. Returns student information along with assignment IDs and submission IDs for detailed lookup. Useful for tracking student progress, identifying submission patterns, or providing academic support. Only teachers can use this tool.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "query": {
                                        "type": "string",
                                        "description": "Search query to match student IDs, names or GitHub usernames (case-insensitive partial matching)"
                                    }
                                },
                                "required": ["query"]
                            }
                        },
                        {
                            "name": "get_submission_code",
                            "description": "Retrieve a list of source code files from a student submission. Returns a list of file paths that can be individually fetched using the get_file_content tool. This approach allows selective file retrieval and avoids large response payloads. Useful for code review, debugging, providing feedback, or AI-assisted analysis of student work. Requires teacher privileges.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "submissionId": {
                                        "type": "number",
                                        "description": "The numeric ID of the submission to retrieve code from"
                                    }
                                },
                                "required": ["submissionId"]
                            }
                        },
                        {
                            "name": "get_submission_info",
                            "description": "Retrieve detailed information about a student submission, including build status, test results, compilation errors, code quality issues, and group member information. This provides a comprehensive report similar to what appears on the build report page. Teachers see additional information including hidden tests. Students can only access their own submissions.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "submissionId": {
                                        "type": "number",
                                        "description": "The numeric ID of the submission to retrieve information from"
                                    }
                                },
                                "required": ["submissionId"]
                            }
                        },
                        {
                            "name": "get_file_content",
                            "description": "Retrieve the content of a specific source file from a student submission. Returns the file content as text with the appropriate MIME type. Use this after calling get_submission_code to retrieve individual file contents. Requires teacher privileges.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "submissionId": {
                                        "type": "number",
                                        "description": "The numeric ID of the submission"
                                    },
                                    "path": {
                                        "type": "string",
                                        "description": "The relative path to the file within the submission (e.g., 'src/main/java/Main.java')"
                                    }
                                },
                                "required": ["submissionId", "path"]
                            }
                        },
                        {
                            "name": "get_submission_git_history",
                            "description": "Retrieve the git commit history of the repository behind a submission, up to the commit that was submitted, with the author and the lines added and removed by each commit. Lets a teacher check how much each group member contributed, for example whether every student made at least one non-trivial commit before the deadline. Only available for assignments whose submission method is GIT, and only to the owner of the assignment and to the teachers it was shared with.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "submissionId": {
                                        "type": "number",
                                        "description": "The submission whose repository is analysed. The history ends at the commit of this submission, not at the current tip of the branch, so that commits made after the deadline don't count. Commits from other branches that were never merged into the submitted commit are ignored."
                                    },
                                    "since": {
                                        "type": "string",
                                        "description": "Only commits from this date on, in ISO-8601 (e.g. '2026-10-15' or '2026-10-15T23:59', in the server's time zone). Isolates one part of a multi-part project, e.g. part 2 without the commits of part 1. Commits are dated by their author date."
                                    },
                                    "until": {
                                        "type": "string",
                                        "description": "Only commits up to this date, in ISO-8601. A date without time includes that whole day. By default, every commit up to the submitted one."
                                    },
                                    "paths": {
                                        "type": "string",
                                        "description": "Comma-separated path prefixes whose changes are counted (default 'src/'), matched by whole file and folder names. Commits that change nothing under them are left out, so files like pom.xml or instructions.md don't count."
                                    },
                                    "includeMerges": {
                                        "type": "boolean",
                                        "description": "By default false: merge commits are left out, since the lines they bring were already counted in the commits that were merged. If true, they are listed and count the lines changed relative to their first parent."
                                    }
                                },
                                "required": [
                                    "submissionId"
                                ]
                            }
                        },
                        {
                            "name": "get_submission_git_blame",
                            "description": "Retrieve, for the files of a submission's repository at the submitted commit, how many lines are currently attributed to each author (git blame). Complements get_submission_git_history: commits show activity, blame shows whose code is still in the submission. Same availability and permissions as get_submission_git_history.",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "submissionId": {
                                        "type": "number",
                                        "description": "The submission to analyse, at its submitted commit"
                                    },
                                    "paths": {
                                        "type": "string",
                                        "description": "Comma-separated path prefixes of the files to analyse (default 'src/main/'), matched by whole file and folder names. Binary files are skipped."
                                    },
                                    "perLine": {
                                        "type": "boolean",
                                        "description": "By default false: only the totals per file and per author. If true, returns the commit and author of each line, in which case paths must name a single file, to keep the response small."
                                    },
                                    "ignoreWhitespace": {
                                        "type": "boolean",
                                        "description": "By default true (like git blame -w): reformatting code doesn't change the author of its lines."
                                    }
                                },
                                "required": [
                                    "submissionId"
                                ]
                            }
                        },
                    {
                        "name": "create_assignment",
                        "description": "Create a new assignment in Drop Project and get back the ssh public key that must be installed as a read-only deploy key on its git repository. The repository must already exist and contain the teacher's Maven project (pom.xml, unit tests and instructions) - Drop Project only reads repositories, it never creates or writes to them. The assignment is created inactive and disconnected; call connect_assignment once the deploy key is in place, and edit_assignment to change any of these settings later. Only teachers can use this tool.",
                        "inputSchema": {
                            "type": "object",
                            "properties": {
                                "assignmentId": {
                                    "type": "string",
                                    "description": "Unique ID of the assignment, also used as the name of the folder where its repository is cloned. Only letters, numbers, hyphens and underscores"
                                },
                                "assignmentName": {
                                    "type": "string",
                                    "description": "Human readable name of the assignment, shown to the students"
                                },
                                "gitRepositoryUrl": {
                                    "type": "string",
                                    "description": "SSH url of the git repository that defines the assignment, e.g. 'git@github.com:owner/repo.git'. Only SSH urls are accepted"
                                },
                                "language": {
                                    "type": "string",
                                    "enum": [
                                        "JAVA",
                                        "KOTLIN"
                                    ],
                                    "description": "Programming language of the assignment. Defaults to JAVA"
                                },
                                "packageName": {
                                    "type": "string",
                                    "description": "Java/Kotlin package of the assignment, e.g. 'org.dropproject.samples'. Without it, Drop Project can't filter the stacktraces shown to the students"
                                },
                                "submissionMethod": {
                                    "type": "string",
                                    "enum": [
                                        "UPLOAD",
                                        "GIT"
                                    ],
                                    "description": "How students submit: UPLOAD of a zip file or connecting their own GIT repository. Defaults to UPLOAD"
                                },
                                "submissionStructure": {
                                    "type": "string",
                                    "enum": [
                                        "COMPACT",
                                        "MAVEN"
                                    ],
                                    "description": "Expected structure of the submitted projects. Defaults to COMPACT"
                                },
                                "dueDate": {
                                    "type": "string",
                                    "description": "Date after which submissions are marked as late, in ISO-8601 format, e.g. '2026-10-15T23:59'. Optional"
                                },
                                "acceptsStudentTests": {
                                    "type": "boolean",
                                    "description": "Whether students are expected to submit their own unit tests"
                                },
                                "minStudentTests": {
                                    "type": "number",
                                    "description": "Minimum number of unit tests that the students must write. Only valid together with acceptsStudentTests"
                                },
                                "calculateStudentTestsCoverage": {
                                    "type": "boolean",
                                    "description": "Whether to calculate the coverage of the students' own tests. Only valid together with acceptsStudentTests"
                                },
                                "coverageVisibleToStudents": {
                                    "type": "boolean",
                                    "description": "Whether the students get to see the coverage of their own tests. Only meaningful together with calculateStudentTestsCoverage"
                                },
                                "hiddenTestsVisibility": {
                                    "type": "string",
                                    "enum": [
                                        "HIDE_EVERYTHING",
                                        "SHOW_OK_NOK",
                                        "SHOW_PROGRESS"
                                    ],
                                    "description": "How much students get to know about the results of the hidden tests"
                                },
                                "mandatoryTestsSuffix": {
                                    "type": "string",
                                    "description": "Suffix of the test methods that students must pass to have their submission considered valid. Optional"
                                },
                                "leaderboardType": {
                                    "type": "string",
                                    "enum": [
                                        "TESTS_OK",
                                        "ELLAPSED",
                                        "COVERAGE"
                                    ],
                                    "description": "Criterion used to sort the leaderboard. Without it, the assignment has no leaderboard"
                                },
                                "cooloffPeriod": {
                                    "type": "number",
                                    "description": "Minutes that students must wait between submissions. Optional"
                                },
                                "maxMemoryMb": {
                                    "type": "number",
                                    "description": "Memory limit, in MB, of the evaluation of each submission. Must be >= 32. Optional"
                                },
                                "minGroupSize": {
                                    "type": "number",
                                    "description": "Minimum number of students per group. Without it, the assignment has no group restrictions"
                                },
                                "maxGroupSize": {
                                    "type": "number",
                                    "description": "Maximum number of students per group. Only valid together with minGroupSize"
                                },
                                "visibility": {
                                    "type": "string",
                                    "enum": [
                                        "PUBLIC",
                                        "ONLY_BY_LINK",
                                        "PRIVATE"
                                    ],
                                    "description": "PUBLIC (listed to every student), ONLY_BY_LINK (the default) or PRIVATE (only the authorized submitters, which then must be filled in)"
                                },
                                "baseAssignmentId": {
                                    "type": "string",
                                    "description": "Links this assignment to the one with this id, as a defense or as a continuation of it (see baseAssignmentKind). The caller must be the owner or an authorized teacher of that assignment. In a defense, the students resubmit the code they had submitted there, changed as the defense asks, and every submission is compared with that base submission. A defense always uses its package and a group size of 1, so packageName, minGroupSize and maxGroupSize are overwritten with those values"
                                },
                                "maxChangedLines": {
                                    "type": "number",
                                    "description": "Maximum number of lines (under src) that a submission may change relatively to the base submission, only enforced after the defense instructions are released. Only valid for a defense. Without it, the difference is measured and shown to the teacher, but never rejected"
                                },
                                "assignees": {
                                    "type": "string",
                                    "description": "Comma separated user ids of the students who are allowed to submit. Without it, any student can submit"
                                },
                                "acl": {
                                    "type": "string",
                                    "description": "Comma separated user ids of the other teachers who may change this assignment. The owner must not be included"
                                },
                                "tags": {
                                    "type": "string",
                                    "description": "Comma separated tags used to organize assignments, e.g. 'project,25/26'"
                                }
                            },
                            "required": [
                                "assignmentId",
                                "assignmentName",
                                "gitRepositoryUrl"
                            ]
                        }
                    },
                    {
                        "name": "edit_assignment",
                        "description": "Change the configuration of an assignment that already exists in Drop Project. Only the settings that are passed are changed: the ones that are left out keep their current value, and the ones that are passed empty are cleared. The id of the assignment and the git repository that defines it can't be changed. Changing a setting that Drop Project cross-checks against the files of that repository validates the assignment again, and marks it inactive if they no longer match. Only the owner of the assignment and the teachers authorized on it can use this tool.",
                        "inputSchema": {
                            "type": "object",
                            "properties": {
                                "assignmentId": {
                                    "type": "string",
                                    "description": "The ID of the assignment to change. It is not itself changeable"
                                },
                                "assignmentName": {
                                    "type": "string",
                                    "description": "Human readable name of the assignment, shown to the students"
                                },
                                "language": {
                                    "type": "string",
                                    "enum": [
                                        "JAVA",
                                        "KOTLIN"
                                    ],
                                    "description": "Programming language of the assignment"
                                },
                                "packageName": {
                                    "type": "string",
                                    "description": "Java/Kotlin package of the assignment, e.g. 'org.dropproject.samples'. Without it, Drop Project can't filter the stacktraces shown to the students"
                                },
                                "submissionMethod": {
                                    "type": "string",
                                    "enum": [
                                        "UPLOAD",
                                        "GIT"
                                    ],
                                    "description": "How students submit: UPLOAD of a zip file or connecting their own GIT repository"
                                },
                                "submissionStructure": {
                                    "type": "string",
                                    "enum": [
                                        "COMPACT",
                                        "MAVEN"
                                    ],
                                    "description": "Expected structure of the submitted projects"
                                },
                                "dueDate": {
                                    "type": "string",
                                    "description": "Date after which submissions are marked as late, in ISO-8601 format, e.g. '2026-10-15T23:59'. Pass an empty string to remove the due date"
                                },
                                "acceptsStudentTests": {
                                    "type": "boolean",
                                    "description": "Whether students are expected to submit their own unit tests"
                                },
                                "minStudentTests": {
                                    "type": "number",
                                    "description": "Minimum number of unit tests that the students must write. Only valid together with acceptsStudentTests"
                                },
                                "calculateStudentTestsCoverage": {
                                    "type": "boolean",
                                    "description": "Whether to calculate the coverage of the students' own tests. Only valid together with acceptsStudentTests"
                                },
                                "coverageVisibleToStudents": {
                                    "type": "boolean",
                                    "description": "Whether the students get to see the coverage of their own tests. Only meaningful together with calculateStudentTestsCoverage"
                                },
                                "hiddenTestsVisibility": {
                                    "type": "string",
                                    "enum": [
                                        "HIDE_EVERYTHING",
                                        "SHOW_OK_NOK",
                                        "SHOW_PROGRESS"
                                    ],
                                    "description": "How much students get to know about the results of the hidden tests"
                                },
                                "mandatoryTestsSuffix": {
                                    "type": "string",
                                    "description": "Suffix of the test methods that students must pass to have their submission considered valid"
                                },
                                "leaderboardType": {
                                    "type": "string",
                                    "enum": [
                                        "TESTS_OK",
                                        "ELLAPSED",
                                        "COVERAGE"
                                    ],
                                    "description": "Criterion used to sort the leaderboard. Pass an empty string to remove the leaderboard"
                                },
                                "cooloffPeriod": {
                                    "type": "number",
                                    "description": "Minutes that students must wait between submissions"
                                },
                                "maxMemoryMb": {
                                    "type": "number",
                                    "description": "Memory limit, in MB, of the evaluation of each submission. Must be >= 32"
                                },
                                "minGroupSize": {
                                    "type": "number",
                                    "description": "Minimum number of students per group. Pass an empty value to remove the group restrictions"
                                },
                                "maxGroupSize": {
                                    "type": "number",
                                    "description": "Maximum number of students per group. Only valid together with minGroupSize"
                                },
                                "visibility": {
                                    "type": "string",
                                    "enum": [
                                        "PUBLIC",
                                        "ONLY_BY_LINK",
                                        "PRIVATE"
                                    ],
                                    "description": "PUBLIC (listed to every student), ONLY_BY_LINK or PRIVATE (only the authorized submitters, which then must be filled in)"
                                },
                                "baseAssignmentId": {
                                    "type": "string",
                                    "description": "Links this assignment to the one with this id, as a defense or as a continuation of it (see baseAssignmentKind). The caller must be the owner or an authorized teacher of that assignment. In a defense, the students resubmit the code they had submitted there, changed as the defense asks, and every submission is compared with that base submission. A defense always uses its package and a group size of 1, so packageName, minGroupSize and maxGroupSize are overwritten with those values. Pass an empty string to unlink it"
                                },
                                "maxChangedLines": {
                                    "type": "number",
                                    "description": "Maximum number of lines (under src) that a submission may change relatively to the base submission, only enforced after the defense instructions are released. Only valid for a defense. Pass an empty value to measure the difference without ever rejecting a submission"
                                },
                                "assignees": {
                                    "type": "string",
                                    "description": "Comma separated user ids of the students who are allowed to submit, replacing the current ones. Pass an empty string to let any student submit"
                                },
                                "acl": {
                                    "type": "string",
                                    "description": "Comma separated user ids of the other teachers who may change this assignment, replacing the current ones. The owner must not be included"
                                },
                                "tags": {
                                    "type": "string",
                                    "description": "Comma separated tags used to organize assignments, replacing the current ones, e.g. 'project,25/26'"
                                }
                            },
                            "required": [
                                "assignmentId"
                            ]
                        }
                    },
                    {
                        "name": "connect_assignment",
                        "description": "Clone the git repository of an assignment into Drop Project and validate the teacher files it contains, returning the validation report. This only works after the public key returned by create_assignment was installed on the repository as a deploy key, and can safely be called again if it wasn't installed yet. Only the owner of the assignment and the teachers authorized on it can use this tool.",
                        "inputSchema": {
                            "type": "object",
                            "properties": {
                                "assignmentId": {
                                    "type": "string",
                                    "description": "The ID of the assignment to connect"
                                }
                            },
                            "required": [
                                "assignmentId"
                            ]
                        }
                    },
                    {
                        "name": "refresh_assignment",
                        "description": "Pull the git repository of an assignment so that Drop Project picks up the commits that were pushed to it, and validate the assignment files again, returning the new validation report. Use it after fixing whatever the previous report complained about. Only the owner of the assignment and the teachers authorized on it can use this tool.",
                        "inputSchema": {
                            "type": "object",
                            "properties": {
                                "assignmentId": {
                                    "type": "string",
                                    "description": "The ID of the assignment to refresh"
                                }
                            },
                            "required": [
                                "assignmentId"
                            ]
                        }
                    },
                    {
                        "name": "set_assignment_active",
                        "description": "Activate or deactivate an assignment, controlling whether students can submit to it. An assignment can only be activated after it was connected to its git repository and its validation report has no errors. Only the owner of the assignment and the teachers authorized on it can use this tool.",
                        "inputSchema": {
                            "type": "object",
                            "properties": {
                                "assignmentId": {
                                    "type": "string",
                                    "description": "The ID of the assignment to activate or deactivate"
                                },
                                "active": {
                                    "type": "boolean",
                                    "description": "true to let students submit to the assignment, false to stop them"
                                }
                            },
                            "required": [
                                "assignmentId",
                                "active"
                            ]
                        }
                    },
                    {
                        "name": "rebuild_submission",
                        "description": "Fully rebuild a submission: build and test it again with the assignment files (e.g. the teacher's tests) as they are now, instead of the ones it was originally built with. Use it after changing an assignment's tests, to apply them to submissions that were already evaluated. The original submission is kept unchanged: the rebuild becomes a new submission, whose ID is returned. The build runs in the background, so use get_submission_info on the new submission to see its results. Only the owner of the assignment and the teachers authorized on it can use this tool.",
                        "inputSchema": {
                            "type": "object",
                            "properties": {
                                "submissionId": {
                                    "type": "number",
                                    "description": "The numeric ID of the submission to rebuild"
                                }
                            },
                            "required": [
                                "submissionId"
                            ]
                        }
                    }
                    ]
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().json(expectedResponse))
    }

    @Test
    fun `mcp get assignment info`() {
        val authHeader = getBearerToken("teacher1")
        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-2",
                "method": "tools/call",
                "params": {
                    "name": "get_assignment_info",
                    "arguments": {
                        "assignmentId": "testMcpAssignment"
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"jsonrpc\":\"2.0\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-2\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("testMcpAssignment")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Test MCP Assignment")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Assignment:")))
    }

    @Test
    fun `mcp get assignment info lists every setting needed to recreate the assignment`() {

        // a teacher who reuses an assignment in the next school year has to repeat all of its settings in the
        // create_assignment call, so get_assignment_info must report them, including the ones that are not set
        assignmentFixtures.createAndSetupAssignment("reusableAssignment", "Reusable Assignment",
            "org.dropProject.samples.sampleJavaAssignment", "UPLOAD", sampleJavaAssignmentRepo,
            assignees = "student1,student2", acl = "teacher2", tags = "project",
            dueDate = "2026-10-15T23:59", minGroupSize = "1", maxGroupSize = "3", visibility = "PRIVATE")

        try {
            val authHeader = getBearerToken("teacher1")
            val requestJson = """
                {
                    "jsonrpc": "2.0",
                    "id": "test-3",
                    "method": "tools/call",
                    "params": {
                        "name": "get_assignment_info",
                        "arguments": {
                            "assignmentId": "reusableAssignment"
                        }
                    }
                }
            """.trimIndent()

            val response = mvc.perform(
                post("/mcp/")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", authHeader)
                    .content(requestJson)
            )
                .andExpect(status().isOk)
                .andReturn().response.contentAsString

            listOf(
                "**assignmentName:** Reusable Assignment",
                "**gitRepositoryUrl:** $sampleJavaAssignmentRepo",
                "**language:** JAVA",
                "**packageName:** org.dropProject.samples.sampleJavaAssignment",
                "**submissionMethod:** UPLOAD",
                "**submissionStructure:** COMPACT",
                "**dueDate:** 2026-10-15T23:59",
                "**acceptsStudentTests:** false",
                "**hiddenTestsVisibility:** SHOW_PROGRESS",
                "**minGroupSize:** 1",
                "**maxGroupSize:** 3",
                "**visibility:** PRIVATE",
                "**baseAssignmentId:** not set",
                "**assignees:** student1,student2",
                "**acl:** teacher2",
                "**tags:** project",
                "**submissionWindows:** not set",
                "**studentsCanDownloadLastSubmission:** false",
                "**cooloffPeriod:** not set"  // settings the assignment doesn't use are reported as unset, not omitted
            ).forEach { assertThat(response, containsString(it)) }

        } finally {
            // cleanup assignment files
            File(dropProjectProperties.assignments.rootLocation, "reusableAssignment").deleteRecursively()
        }
    }

    @Test
    fun `mcp search assignments`() {
        val authHeader = getBearerToken("teacher1")
        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-3",
                "method": "tools/call",
                "params": {
                    "name": "search_assignments",
                    "arguments": {
                        "query": "java"
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"jsonrpc\":\"2.0\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-3\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Found")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Test Project (for automatic tests)")))
    }

    @Test
    fun `mcp get submission code`() {
        val authHeader = getBearerToken("teacher1")

        // First, create a submission
        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj",
            User("student1", "", mutableListOf(SimpleGrantedAuthority("ROLE_STUDENT"))))

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-4",
                "method": "tools/call",
                "params": {
                    "name": "get_submission_code",
                    "arguments": {
                        "submissionId": ${submissionId}
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"jsonrpc\":\"2.0\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-4\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("# Submission ${submissionId} - Source Files")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Assignment:** testJavaProj")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("## Available Files")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("get_file_content")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("src/main/java/org/dropProject/sampleAssignments/testProj/Main.java")))
    }

    @Test
    fun `try to get the submission code with a student token`() {
        // the token only carries the roles that its owner had when it was generated, so a student token must not be
        // able to reach the teacher-only tools
        val authHeader = getBearerToken("student1", role = "ROLE_STUDENT")

        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj", STUDENT_1)

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-4",
                "method": "tools/call",
                "params": {
                    "name": "get_submission_code",
                    "arguments": {
                        "submissionId": ${submissionId}
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"error\"")))
            .andExpect(content().string(
                org.hamcrest.Matchers.containsString("is not allowed to access submission code")))
            .andExpect(content().string(
                org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("## Available Files"))))
    }

    @Test
    fun `mcp get submission info`() {
        val authHeader = getBearerToken("teacher1")

        // First, create a submission
        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj",
            User("student1", "", mutableListOf(SimpleGrantedAuthority("ROLE_STUDENT"))))

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-5",
                "method": "tools/call",
                "params": {
                    "name": "get_submission_info",
                    "arguments": {
                        "submissionId": ${submissionId}
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"jsonrpc\":\"2.0\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-5\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("# Build Report for Submission ${submissionId}")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Assignment:** testJavaProj")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Submitted:**")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Total Submissions:**")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("## Group Members")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("## Results Summary")))

    }

    @Test
    fun `mcp get file content`() {
        val authHeader = getBearerToken("teacher1")

        // First, create a submission
        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj",
            User("student1", "", mutableListOf(SimpleGrantedAuthority("ROLE_STUDENT"))))

        // Read a specific file
        val filePath = "src/main/java/org/dropProject/sampleAssignments/testProj/Main.java"
        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-6",
                "method": "tools/call",
                "params": {
                    "name": "get_file_content",
                    "arguments": {
                        "submissionId": ${submissionId},
                        "path": "$filePath"
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"jsonrpc\":\"2.0\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-6\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"type\":\"text\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"mimeType\":\"text/x-java\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("class Main")))
    }

    @Test
    fun `mcp search student returns the matching students and their submission history`() {
        val authHeader = getBearerToken("teacher1")

        // seed a student with one submission, without going through a real build
        val group = ProjectGroup()
        projectGroupRepository.save(group)
        val author = Author(name = "Gandalf Grey", userId = "gandalf")
        author.group = group
        authorRepository.save(author)
        val submission = Submission(submissionId = "1", submissionDate = Date(),
            status = SubmissionStatus.VALIDATED.code, statusDate = Date(), assignmentId = "testJavaProj",
            assignmentGitHash = null, submitterUserId = "gandalf")
        submission.group = group
        submissionRepository.save(submission)

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-8",
                "method": "tools/call",
                "params": {
                    "name": "search_student",
                    "arguments": {
                        "query": "gand"
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-8\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Found 1 student(s) matching 'gand'")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("# Student: Gandalf Grey")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Student ID:** gandalf")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("## Submission History (1 assignment(s))")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Assignment ID:** testJavaProj")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("**Status:** VALIDATED")))
    }

    @Test
    fun `mcp search student without submissions reports the empty history`() {
        val authHeader = getBearerToken("teacher1")

        val group = ProjectGroup()
        projectGroupRepository.save(group)
        val author = Author(name = "Bilbo Baggins", userId = "bilbo")
        author.group = group
        authorRepository.save(author)

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-9",
                "method": "tools/call",
                "params": {
                    "name": "search_student",
                    "arguments": {
                        "query": "bilbo"
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Found 1 student(s) matching 'bilbo'")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("No submissions found for this student.")))
    }

    @Test
    fun `mcp search student with no matches reports it`() {
        val authHeader = getBearerToken("teacher1")

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-10",
                "method": "tools/call",
                "params": {
                    "name": "search_student",
                    "arguments": {
                        "query": "nobodyWithThisName"
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("No students found matching 'nobodyWithThisName'")))
    }

    @Test
    fun `mcp get submission info for a nonexistent submission reports it`() {
        val authHeader = getBearerToken("teacher1")

        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "test-11",
                "method": "tools/call",
                "params": {
                    "name": "get_submission_info",
                    "arguments": {
                        "submissionId": 99999
                    }
                }
            }
        """.trimIndent()

        mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andExpect(content().string(org.hamcrest.Matchers.containsString("\"id\":\"test-11\"")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Submission not found or inaccessible")))
    }

    /**
     * Calls a tool and returns the body of the response, so that the assertions can be made on it.
     */
    private fun callTool(toolName: String, arguments: String, authHeader: String): String {
        val requestJson = """
            {
                "jsonrpc": "2.0",
                "id": "tool-call",
                "method": "tools/call",
                "params": {
                    "name": "$toolName",
                    "arguments": $arguments
                }
            }
        """.trimIndent()

        return mvc.perform(
            post("/mcp/")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .content(requestJson)
        )
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
    }

    @Test
    fun `mcp create assignment`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "mcpCreatedAssignment",
                "assignmentName": "Assignment created through MCP",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "packageName": "org.dropproject.samples",
                "language": "KOTLIN",
                "tags": "mcp,sample",
                "acl": "teacher2",
                "assignees": "student1,student2",
                "submissionWindows": "2026-11-03 14:00-16:00, 2026-11-03 9:00 - 11:00"
            }
        """.trimIndent(), authHeader)

        // the public key is what the teacher has to install on the repository, so it must come back
        assertThat(response, containsString("ssh-rsa "))
        assertThat(response, containsString("settings/keys"))
        assertThat(response, containsString("connect_assignment"))
        // the private key must never leave the server
        assertThat(response, not(containsString("PRIVATE KEY")))

        val assignment = assignmentRepository.findById("mcpCreatedAssignment").get()
        assertEquals("Assignment created through MCP", assignment.name)
        assertEquals("teacher1", assignment.ownerUserId)
        assertEquals(Language.KOTLIN, assignment.language)
        assertEquals("2026-11-03 09:00-11:00, 2026-11-03 14:00-16:00", assignment.submissionWindowsText)
        assertNotNull(assignment.gitRepositoryPubKey)
        assertNotNull(assignment.gitRepositoryPrivKey)

        // it was not connected to git yet, so it can't be usable
        assertFalse(assignment.active)
        assertNull(assignment.gitCurrentHash)

        assertEquals(listOf("student1", "student2"),
            assigneeRepository.findByAssignmentIdOrderByAuthorUserId("mcpCreatedAssignment").map { it.authorUserId })
        assertEquals(listOf("teacher2"),
            assignmentACLRepository.findByAssignmentId("mcpCreatedAssignment").map { it.userId })
    }

    @Test
    fun `try to create an assignment with an id that is already taken`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "assignmentName": "Duplicated",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("An assignment already exists with this ID"))
        assertThat(response, containsString("\"isError\":true"))

        // the existing assignment was left alone
        assertEquals("Test MCP Assignment", assignmentRepository.findById("testMcpAssignment").get().name)
    }

    @Test
    fun `try to create an assignment with a non ssh git url`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "httpsAssignment",
                "assignmentName": "Cloned over https",
                "gitRepositoryUrl": "https://github.com/drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("Only SSH style urls are accepted"))
        assertFalse(assignmentRepository.existsById("httpsAssignment"))
    }

    @Test
    fun `try to create an assignment with an invalid id`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "not a valid id",
                "assignmentName": "Invalid",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("must only contain letters, numbers, hyphens and underscores"))
    }

    @Test
    fun `try to create an assignment with a student token`() {
        val authHeader = getBearerToken("student1", "ROLE_STUDENT")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "studentCreatedAssignment",
                "assignmentName": "Created by a student",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("Only teachers can create assignments"))
        assertFalse(assignmentRepository.existsById("studentCreatedAssignment"))
    }

    @Test
    fun `try to get the info of an assignment with a student token`() {
        val response = callTool("get_assignment_info", """{"assignmentId": "testMcpAssignment"}""",
            getBearerToken("student1", "ROLE_STUDENT"))

        assertThat(response, containsString("Only teachers can see the details of an assignment"))
        assertThat(response, not(containsString("Test MCP Assignment")))
    }

    @Test
    fun `try to get the info of an assignment of another teacher`() {
        val response = callTool("get_assignment_info", """{"assignmentId": "testMcpAssignment"}""",
            getBearerToken("teacher2"))

        assertThat(response, containsString("is only available to its owner"))
        assertThat(response, not(containsString("Test MCP Assignment")))
    }

    @Test
    fun `try to search assignments with a student token`() {
        val response = callTool("search_assignments", """{"query": "test"}""",
            getBearerToken("student1", "ROLE_STUDENT"))

        assertThat(response, containsString("Only teachers can search assignments"))
        assertThat(response, not(containsString("testMcpAssignment")))
    }

    @Test
    fun `try to search students with a student token`() {
        val group = ProjectGroup()
        projectGroupRepository.save(group)
        val author = Author(name = "Gandalf Grey", userId = "gandalf")
        author.group = group
        authorRepository.save(author)

        val response = callTool("search_student", """{"query": "gandalf"}""",
            getBearerToken("student1", "ROLE_STUDENT"))

        assertThat(response, containsString("Only teachers can search students"))
        assertThat(response, not(containsString("Gandalf Grey")))
    }

    @Test
    fun `connect assignment reports that the deploy key is missing`() {
        val authHeader = getBearerToken("teacher1")

        callTool("create_assignment", """
            {
                "assignmentId": "notConnectedYet",
                "assignmentName": "Not connected yet",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/thisRepositoryDoesNotExist.git"
            }
        """.trimIndent(), authHeader)

        val response = callTool("connect_assignment", """{"assignmentId": "notConnectedYet"}""", authHeader)

        assertThat(response, containsString("\"isError\":true"))
        assertThat(response, containsString("Could not connect"))
        // the key is repeated, so that it can be installed without having to go back to create_assignment
        assertThat(response, containsString("ssh-rsa "))
        assertThat(response, containsString("connect_assignment again"))

        assertNull(assignmentRepository.findById("notConnectedYet").get().gitCurrentHash)
    }

    @Test
    fun `try to connect an assignment of another teacher`() {
        val authHeader = getBearerToken("teacher1")

        callTool("create_assignment", """
            {
                "assignmentId": "ownedByTeacher1",
                "assignmentName": "Owned by teacher1",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        val response = callTool("connect_assignment", """{"assignmentId": "ownedByTeacher1"}""",
            getBearerToken("teacher2"))

        assertThat(response, containsString("is only available to its owner"))
    }

    @Test
    fun `try to activate an assignment that is not connected to git`() {
        val authHeader = getBearerToken("teacher1")

        callTool("create_assignment", """
            {
                "assignmentId": "neverConnected",
                "assignmentName": "Never connected",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        val response = callTool("set_assignment_active",
            """{"assignmentId": "neverConnected", "active": true}""", authHeader)

        assertThat(response, containsString("\"isError\":true"))
        assertThat(response, containsString("not connected to its git repository yet"))
        assertFalse(assignmentRepository.findById("neverConnected").get().active)
    }

    @Test
    fun `deactivate an assignment`() {
        val authHeader = getBearerToken("teacher1")

        // testMcpAssignment is created active by the fixture
        val response = callTool("set_assignment_active",
            """{"assignmentId": "testMcpAssignment", "active": false}""", authHeader)

        assertThat(response, containsString("is now inactive"))
        assertFalse(assignmentRepository.findById("testMcpAssignment").get().active)
    }

    @Test
    fun `try to refresh an assignment that was never connected to git`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("refresh_assignment", """{"assignmentId": "testMcpAssignment"}""", authHeader)

        assertThat(response, containsString("\"isError\":true"))
        assertThat(response, containsString("Could not refresh"))
    }

    @Test
    fun `mcp edit assignment only changes the settings that were passed`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "assignmentName": "Renamed through MCP",
                "dueDate": "2026-10-15T23:59",
                "tags": "mcp,25/26",
                "cooloffPeriod": 10
            }
        """.trimIndent(), authHeader)

        // the answer describes the changes with the names of the arguments that made them
        assertThat(response, containsString("was updated"))
        assertThat(response, containsString("assignmentName: Test MCP Assignment -> Renamed through MCP"))
        assertThat(response, containsString("dueDate: not set -> 2026-10-15T23:59"))
        assertThat(response, containsString("tags: not set -> mcp,25/26"))
        assertThat(response, containsString("cooloffPeriod: not set -> 10"))

        val assignment = assignmentRepository.findById("testMcpAssignment").get()
        assertEquals("Renamed through MCP", assignment.name)
        assertEquals(10, assignment.cooloffPeriod)
        assertEquals(listOf("25/26", "mcp"), assignment.tagsStr.sorted())

        // the settings that were not passed were left alone
        assertEquals("org.dropProject.samples.testAssignment", assignment.packageName)
        assertEquals(Language.JAVA, assignment.language)
        assertEquals("git://dummy", assignment.gitRepositoryUrl)
        assertEquals("teacher1", assignment.ownerUserId)
    }

    @Test
    fun `mcp edit assignment sets and validates the allowed ips`() {
        val authHeader = getBearerToken("teacher1")

        val invalid = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "allowedIps": "10.12.33.*, 10.12.33"
            }
        """.trimIndent(), authHeader)
        assertThat(invalid, containsString("\"isError\":true"))
        assertThat(invalid, containsString("'10.12.33' is not an IPv4 address"))
        assertNull(assignmentRepository.findById("testMcpAssignment").get().allowedIps)

        // stored normalized
        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "allowedIps": " 10.12.33.* ,172.18.*"
            }
        """.trimIndent(), authHeader)
        assertThat(response, containsString("allowedIps: not set -> 10.12.33.*, 172.18.*"))
        assertEquals("10.12.33.*, 172.18.*", assignmentRepository.findById("testMcpAssignment").get().allowedIps)

        callTool("edit_assignment", """{ "assignmentId": "testMcpAssignment", "allowedIps": "" }""", authHeader)
        assertNull(assignmentRepository.findById("testMcpAssignment").get().allowedIps)
    }

    @Test
    fun `mcp edit assignment sets and validates the submission windows`() {
        val authHeader = getBearerToken("teacher1")

        val invalid = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "submissionWindows": "2026-11-03 09:00-11:00, 2026-11-03 16:00-14:00"
            }
        """.trimIndent(), authHeader)
        assertThat(invalid, containsString("\"isError\":true"))
        assertThat(invalid, containsString("'2026-11-03 16:00-14:00' closes before it opens"))
        assertNull(assignmentRepository.findById("testMcpAssignment").get().submissionWindowsText)

        // stored normalized
        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "submissionWindows": "2026-11-03 14:00 - 16:00, 2026-11-03 9:00-11:00"
            }
        """.trimIndent(), authHeader)
        assertThat(response, containsString(
            "submissionWindows: not set -> 2026-11-03 09:00-11:00, 2026-11-03 14:00-16:00"))
        assertEquals("2026-11-03 09:00-11:00, 2026-11-03 14:00-16:00",
            assignmentRepository.findById("testMcpAssignment").get().submissionWindowsText)

        callTool("edit_assignment", """{ "assignmentId": "testMcpAssignment", "submissionWindows": "" }""", authHeader)
        assertNull(assignmentRepository.findById("testMcpAssignment").get().submissionWindowsText)
    }

    @Test
    fun `mcp edit assignment lets students download their last submission`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment",
            """{ "assignmentId": "testMcpAssignment", "studentsCanDownloadLastSubmission": true }""", authHeader)
        assertThat(response, containsString("studentsCanDownloadLastSubmission: false -> true"))
        assertTrue(assignmentRepository.findById("testMcpAssignment").get().studentsCanDownloadLastSubmission)
    }

    @Test
    fun `mcp get assignment info tells whether the submission windows are open right now`() {
        val authHeader = getBearerToken("teacher1")

        val withoutWindows = callTool("get_assignment_info", """{ "assignmentId": "testMcpAssignment" }""", authHeader)
        assertThat(withoutWindows, not(containsString("Submission windows status")))

        callTool("edit_assignment", """
            { "assignmentId": "testMcpAssignment", "submissionWindows": "2026-11-03 09:00-11:00" }
        """.trimIndent(), authHeader)

        fakeClock.setNow(LocalDateTime.parse("2026-11-03T10:00:00"))
        assertThat(callTool("get_assignment_info", """{ "assignmentId": "testMcpAssignment" }""", authHeader),
            containsString("**Submission windows status:** Open now, until 11:00"))

        fakeClock.setNow(LocalDateTime.parse("2026-11-03T12:00:00"))
        assertThat(callTool("get_assignment_info", """{ "assignmentId": "testMcpAssignment" }""", authHeader),
            containsString("**Submission windows status:** Closed. There are no more windows"))
    }

    @Test
    fun `mcp edit assignment clears the settings that are passed empty`() {
        val authHeader = getBearerToken("teacher1")

        callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "dueDate": "2026-10-15T23:59",
                "leaderboardType": "TESTS_OK",
                "minGroupSize": 2,
                "maxGroupSize": 4
            }
        """.trimIndent(), authHeader)

        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "dueDate": "",
                "leaderboardType": "",
                "minGroupSize": null,
                "maxGroupSize": null
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("dueDate: 2026-10-15T23:59 -> not set"))
        assertThat(response, containsString("leaderboardType: TESTS_OK -> not set"))
        assertThat(response, containsString("minGroupSize: 2 -> not set"))

        val assignment = assignmentRepository.findById("testMcpAssignment").get()
        assertNull(assignment.dueDate)
        assertNull(assignment.leaderboardType)
        assertFalse(assignment.showLeaderBoard)
        assertNull(assignment.projectGroupRestrictions)
    }

    @Test
    fun `mcp edit assignment replaces the assignees and the authorized teachers`() {
        val authHeader = getBearerToken("teacher1")

        callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "assignees": "student1,student2",
                "acl": "teacher2"
            }
        """.trimIndent(), authHeader)

        assertEquals(listOf("student1", "student2"),
            assigneeRepository.findByAssignmentIdOrderByAuthorUserId("testMcpAssignment").map { it.authorUserId })
        assertEquals(listOf("teacher2"),
            assignmentACLRepository.findByAssignmentId("testMcpAssignment").map { it.userId })

        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "assignees": "student3",
                "acl": ""
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("assignees: student1,student2 -> student3"))
        assertThat(response, containsString("acl: teacher2 -> not set"))

        assertEquals(listOf("student3"),
            assigneeRepository.findByAssignmentIdOrderByAuthorUserId("testMcpAssignment").map { it.authorUserId })
        assertEquals(emptyList<String>(),
            assignmentACLRepository.findByAssignmentId("testMcpAssignment").map { it.userId })
    }

    @Test
    fun `mcp edit assignment reports that nothing changed`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "assignmentName": "Test MCP Assignment"}""", authHeader)

        assertThat(response, containsString("Nothing changed"))
    }

    @Test
    fun `mcp edit assignment warns about the submissions that were already evaluated`() {
        val authHeader = getBearerToken("teacher1")

        // seed a submission of the default assignment, without going through a real build
        val group = ProjectGroup()
        projectGroupRepository.save(group)
        val author = Author(name = "Gandalf Grey", userId = "gandalf")
        author.group = group
        authorRepository.save(author)
        val submission = Submission(submissionId = "1", submissionDate = Date(),
            status = SubmissionStatus.VALIDATED.code, statusDate = Date(), assignmentId = "testMcpAssignment",
            assignmentGitHash = null, submitterUserId = "gandalf")
        submission.group = group
        submissionRepository.save(submission)

        // the package name is used to evaluate the submissions, so the ones that already exist became stale
        val response = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "packageName": "org.dropProject.samples.renamed"}""", authHeader)

        assertThat(response, containsString("1 submission(s) were evaluated with the previous configuration"))

        // a change that has nothing to do with the evaluation doesn't warn about anything
        val otherResponse = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "assignmentName": "Renamed"}""", authHeader)

        assertThat(otherResponse, not(containsString("previous configuration")))
    }

    @Test
    fun `try to change the git repository of an assignment`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testMcpAssignment",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("gitRepositoryUrl can't be changed"))
        assertEquals("git://dummy", assignmentRepository.findById("testMcpAssignment").get().gitRepositoryUrl)
    }

    @Test
    fun `try to edit a setting that doesn't exist`() {
        val authHeader = getBearerToken("teacher1")

        // a typo must not be silently ignored, since the caller would believe the change was made
        val response = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "assignmentPackage": "org.dropproject"}""", authHeader)

        assertThat(response, containsString("Unknown argument(s): assignmentPackage"))
        assertEquals("org.dropProject.samples.testAssignment",
            assignmentRepository.findById("testMcpAssignment").get().packageName)
    }

    @Test
    fun `try to edit an assignment into an invalid configuration`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "minStudentTests": 2}""", authHeader)

        assertThat(response, containsString("\"isError\":true"))
        assertThat(response, containsString("The assignment was not changed"))
        assertThat(response, containsString("you must check 'Accepts student tests'"))
        assertNull(assignmentRepository.findById("testMcpAssignment").get().minStudentTests)
    }

    @Test
    fun `try to edit an assignment of another teacher`() {
        val response = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "assignmentName": "Stolen"}""", getBearerToken("teacher2"))

        assertThat(response, containsString("is only available to its owner"))
        assertEquals("Test MCP Assignment", assignmentRepository.findById("testMcpAssignment").get().name)
    }

    @Test
    fun `try to edit an assignment with a student token`() {
        val authHeader = getBearerToken("student1", "ROLE_STUDENT")

        val response = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "assignmentName": "Changed by a student"}""", authHeader)

        assertThat(response, containsString("Only teachers can edit assignments"))
        assertEquals("Test MCP Assignment", assignmentRepository.findById("testMcpAssignment").get().name)
    }

    @Test
    fun `mcp edit assignment validates the assignment again when the change affects its files`() {

        assignmentFixtures.createAndSetupAssignment("connectedAssignment", "Connected Assignment",
            "org.dropProject.samples.sampleJavaAssignment", "UPLOAD", sampleJavaAssignmentRepo,
            activateRightAfterCloning = true)

        try {
            val authHeader = getBearerToken("teacher1")

            // the coverage of the student tests is calculated with the teacher's pom.xml, which isn't prepared for
            // it, so the assignment becomes unusable and must not stay open to submissions
            val response = callTool("edit_assignment", """
                {
                    "assignmentId": "connectedAssignment",
                    "acceptsStudentTests": true,
                    "minStudentTests": 1,
                    "calculateStudentTestsCoverage": true
                }
            """.trimIndent(), authHeader)

            assertThat(response, containsString("calculateStudentTestsCoverage: false -> true"))
            assertThat(response, containsString("Validation report"))
            assertThat(response, containsString("ERROR: POM file is not prepared to calculate coverage"))
            assertThat(response, containsString("was marked inactive"))
            assertFalse(assignmentRepository.findById("connectedAssignment").get().active)

            // going back makes the assignment valid again, although reactivating it is a separate decision
            val fixed = callTool("edit_assignment",
                """{"assignmentId": "connectedAssignment", "calculateStudentTestsCoverage": false}""", authHeader)

            assertThat(fixed, containsString("Validation report"))
            assertThat(fixed, not(containsString("ERROR")))
            assertThat(fixed, not(containsString("was marked inactive")))
            assertFalse(assignmentRepository.findById("connectedAssignment").get().active)

        } finally {
            // cleanup assignment files
            File(dropProjectProperties.assignments.rootLocation, "connectedAssignment").deleteRecursively()
        }
    }

    @Test
    fun `mcp create a defense assignment`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "mcpDefenseAssignment",
                "assignmentName": "Defense created through MCP",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentId": "testMcpAssignment",
                "maxChangedLines": 60,
                "packageName": "org.dropproject.ignored",
                "minGroupSize": 2,
                "maxGroupSize": 4,
                "visibility": "PRIVATE",
                "assignees": "student1,student2"
            }
        """.trimIndent(), authHeader)

        // the answer must say what a defense means, since the caller doesn't choose all of it
        assertThat(response, containsString("Defense of 'testMcpAssignment'"))
        assertThat(response, containsString("connect_assignment"))

        val assignment = assignmentRepository.findById("mcpDefenseAssignment").get()
        assertEquals("testMcpAssignment", assignment.baseAssignmentId)
        assertEquals(60, assignment.maxChangedLines)

        // the students submit the very code they had submitted to the project assignment, individually, so neither
        // the package nor the group size are the defense's to choose
        assertEquals("org.dropProject.samples.testAssignment", assignment.packageName)
        assertEquals(1, assignment.projectGroupRestrictions!!.minGroupSize)
        assertEquals(1, assignment.projectGroupRestrictions!!.maxGroupSize)

        // the defense itself only starts when the teacher releases the instructions
        assertFalse(assignment.defenseInstructionsReleased)

        // without a kind, a link is a defense, which is what every link was before there were continuations
        assertEquals(BaseAssignmentKind.DEFENSE, assignment.baseAssignmentKind)
    }

    @Test
    fun `mcp create a continuation assignment`() {
        // the previous part, whose teachers, group size and exceptions the continuation inherits
        val base = assignmentRepository.findById("testMcpAssignment").get()
        base.projectGroupRestrictions = projectGroupRestrictionsRepository.save(
            ProjectGroupRestrictions(minGroupSize = 2, maxGroupSize = 2, exceptions = "student9"))
        assignmentRepository.save(base)
        assignmentACLRepository.save(AssignmentACL(assignmentId = "testMcpAssignment", userId = "teacher2"))

        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "mcpContinuationAssignment",
                "assignmentName": "Continuation created through MCP",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentId": "testMcpAssignment",
                "baseAssignmentKind": "CONTINUATION",
                "packageName": "org.dropproject.ignored"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("Continuation of 'testMcpAssignment'"))
        assertThat(response, not(containsString("Defense of")))

        val assignment = assignmentRepository.findById("mcpContinuationAssignment").get()
        assertEquals(BaseAssignmentKind.CONTINUATION, assignment.baseAssignmentKind)
        assertTrue(assignment.isContinuation())
        assertFalse(assignment.isDefense())
        assertEquals("org.dropProject.samples.testAssignment", assignment.packageName)
        assertEquals(2, assignment.projectGroupRestrictions!!.minGroupSize)
        assertEquals(2, assignment.projectGroupRestrictions!!.maxGroupSize)
        assertEquals("student9", assignment.projectGroupRestrictions!!.exceptions)
        assertEquals(listOf("teacher2"),
            assignmentACLRepository.findByAssignmentId("mcpContinuationAssignment").map { it.userId })

        val info = callTool("get_assignment_info", """{"assignmentId": "mcpContinuationAssignment"}""", authHeader)
        assertThat(info, containsString("**baseAssignmentKind:** CONTINUATION"))
    }

    @Test
    fun `a continuation keeps the group size and teachers that the call passes`() {
        val base = assignmentRepository.findById("testMcpAssignment").get()
        base.projectGroupRestrictions = projectGroupRestrictionsRepository.save(
            ProjectGroupRestrictions(minGroupSize = 2, maxGroupSize = 2))
        assignmentRepository.save(base)
        assignmentACLRepository.save(AssignmentACL(assignmentId = "testMcpAssignment", userId = "teacher2"))

        val authHeader = getBearerToken("teacher1")

        callTool("create_assignment", """
            {
                "assignmentId": "mcpContinuationAssignment",
                "assignmentName": "Continuation created through MCP",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentId": "testMcpAssignment",
                "baseAssignmentKind": "CONTINUATION",
                "minGroupSize": 1,
                "maxGroupSize": 3,
                "acl": "teacher3"
            }
        """.trimIndent(), authHeader)

        val assignment = assignmentRepository.findById("mcpContinuationAssignment").get()
        assertEquals(1, assignment.projectGroupRestrictions!!.minGroupSize)
        assertEquals(3, assignment.projectGroupRestrictions!!.maxGroupSize)
        assertEquals(listOf("teacher3"),
            assignmentACLRepository.findByAssignmentId("mcpContinuationAssignment").map { it.userId })
    }

    @Test
    fun `try to create a continuation with a line budget or without the assignment it continues`() {
        val authHeader = getBearerToken("teacher1")

        val withBudget = callTool("create_assignment", """
            {
                "assignmentId": "mcpContinuationAssignment",
                "assignmentName": "Continuation created through MCP",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentId": "testMcpAssignment",
                "baseAssignmentKind": "CONTINUATION",
                "maxChangedLines": 60
            }
        """.trimIndent(), authHeader)
        assertThat(withBudget, containsString("maxChangedLines is only valid for a defense"))

        val withoutBase = callTool("create_assignment", """
            {
                "assignmentId": "mcpContinuationAssignment",
                "assignmentName": "Continuation created through MCP",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentKind": "CONTINUATION"
            }
        """.trimIndent(), authHeader)
        assertThat(withoutBase, containsString("Choose the assignment that this one is a continuation of"))

        assertFalse(assignmentRepository.findById("mcpContinuationAssignment").isPresent)
    }

    @Test
    fun `try to create a defense of an assignment that belongs to another teacher`() {
        val authHeader = getBearerToken("teacher2")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "mcpDefenseAssignment",
                "assignmentName": "Defense of someone else's assignment",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentId": "testMcpAssignment"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("\"isError\":true"))
        assertThat(response, containsString("not authorized to manage the assignment testMcpAssignment"))
        assertFalse(assignmentRepository.existsById("mcpDefenseAssignment"))
    }

    @Test
    fun `try to create a defense of an assignment that doesn't exist`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("create_assignment", """
            {
                "assignmentId": "mcpDefenseAssignment",
                "assignmentName": "Defense of nothing",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "baseAssignmentId": "inexistentAssignment"
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("The assignment inexistentAssignment doesn't exist"))
        assertFalse(assignmentRepository.existsById("mcpDefenseAssignment"))
    }

    @Test
    fun `try to limit the changed lines of an assignment that is not a defense`() {
        val authHeader = getBearerToken("teacher1")

        // without a base submission to compare with, there is nothing to count the changed lines against, so this
        // has to fail instead of being silently dropped
        val response = callTool("create_assignment", """
            {
                "assignmentId": "mcpDefenseAssignment",
                "assignmentName": "Not a defense",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git",
                "maxChangedLines": 60
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("maxChangedLines is only valid together with baseAssignmentId"))
        assertFalse(assignmentRepository.existsById("mcpDefenseAssignment"))

        val onEdit = callTool("edit_assignment",
            """{"assignmentId": "testMcpAssignment", "maxChangedLines": 60}""", authHeader)

        assertThat(onEdit, containsString("maxChangedLines is only valid together with baseAssignmentId"))
        assertNull(assignmentRepository.findById("testMcpAssignment").get().maxChangedLines)
    }

    @Test
    fun `mcp edit assignment keeps the defense settings that were not passed`() {
        // the linked assignment is the default one, so that the package the defense inherits doesn't change
        assignmentFixtures.createDefenseAssignment(maxChangedLines = 50)

        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment", """
            {
                "assignmentId": "testJavaProjDefense",
                "assignmentName": "Renamed defense",
                "maxChangedLines": 80
            }
        """.trimIndent(), authHeader)

        assertThat(response, containsString("maxChangedLines: 50 -> 80"))

        val assignment = assignmentRepository.findById("testJavaProjDefense").get()
        assertEquals("Renamed defense", assignment.name)
        assertEquals(80, assignment.maxChangedLines)
        // editing anything else must not silently unlink the defense
        assertEquals("testJavaProj", assignment.baseAssignmentId)
    }

    @Test
    fun `mcp edit assignment turns a defense back into a normal assignment`() {
        assignmentFixtures.createDefenseAssignment(maxChangedLines = 50, defenseInstructionsReleased = true)

        val authHeader = getBearerToken("teacher1")

        val response = callTool("edit_assignment",
            """{"assignmentId": "testJavaProjDefense", "baseAssignmentId": ""}""", authHeader)

        assertThat(response, containsString("baseAssignmentId: testJavaProj -> not set"))
        // the line budget and the released instructions are meaningless without a submission to compare with
        assertThat(response, containsString("maxChangedLines: 50 -> not set"))

        val assignment = assignmentRepository.findById("testJavaProjDefense").get()
        assertNull(assignment.baseAssignmentId)
        assertNull(assignment.maxChangedLines)
        assertFalse(assignment.defenseInstructionsReleased)
    }

    @Test
    fun `mcp get assignment info reports the defense settings`() {
        assignmentFixtures.createDefenseAssignment(maxChangedLines = 50)

        val authHeader = getBearerToken("teacher1")

        val response = callTool("get_assignment_info", """{"assignmentId": "testJavaProjDefense"}""", authHeader)

        assertThat(response, containsString("**baseAssignmentId:** testJavaProj"))
        assertThat(response, containsString("**maxChangedLines:** 50"))
    }

    @Test
    fun `mcp get assignment submissions`() {
        val authHeader = getBearerToken("teacher1")

        submissionFixtures.uploadProject("projectOK", "testJavaProj", STUDENT_1)

        val response = callTool("get_assignment_submissions", """{"assignmentId": "testJavaProj"}""", authHeader)

        assertThat(response, containsString("# Submissions for"))
        assertThat(response, containsString("**Groups with submissions:** 1"))
        assertThat(response, containsString("## Latest submission of each group"))
        assertThat(response, containsString("student1"))
        assertThat(response, containsString("**Status:** VALIDATED"))
        assertThat(response, containsString("**Teacher tests:**"))
    }

    @Test
    fun `mcp get assignment submissions of an assignment without submissions`() {
        val authHeader = getBearerToken("teacher1")

        val response = callTool("get_assignment_submissions", """{"assignmentId": "testJavaProj"}""", authHeader)

        assertThat(response, containsString("**Groups with submissions:** 0"))
        assertThat(response, containsString("No submissions yet."))
    }

    @Test
    fun `try to get the submissions of an assignment of another teacher`() {
        callTool("create_assignment", """
            {
                "assignmentId": "ownedByTeacher1",
                "assignmentName": "Owned by teacher1",
                "gitRepositoryUrl": "git@github.com:drop-project-edu/sampleJavaAssignment.git"
            }
        """.trimIndent(), getBearerToken("teacher1"))

        val response = callTool("get_assignment_submissions", """{"assignmentId": "ownedByTeacher1"}""",
            getBearerToken("teacher2"))

        assertThat(response, containsString("is only available to its owner"))
    }

    @Test
    fun `mcp rebuild submission creates a new submission and keeps the original`() {
        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj", STUDENT_1)

        val response = callTool("rebuild_submission", """{"submissionId": $submissionId}""",
            getBearerToken("teacher1"))

        val rebuiltSubmission = submissionRepository.findAll().single { it.id != submissionId.toLong() }
        assertThat(response, containsString("Submission $submissionId was rebuilt as submission ${rebuiltSubmission.id}"))
        assertThat(response, containsString("**Status:** ${SubmissionStatus.VALIDATED_REBUILT.description}"))
        assertThat(response, not(containsString("\"error\"")))

        // the rebuild is a clone of the original submission, which is kept as it was
        assertEquals(SubmissionStatus.VALIDATED_REBUILT, rebuiltSubmission.getStatus())
        assertEquals(STUDENT_1.username, rebuiltSubmission.submitterUserId)
        assertEquals(SubmissionStatus.VALIDATED, submissionRepository.findById(submissionId.toLong()).get().getStatus())
    }

    @Test
    fun `try to rebuild a submission of another teacher's assignment`() {
        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj", STUDENT_1)

        val response = callTool("rebuild_submission", """{"submissionId": $submissionId}""",
            getBearerToken("teacher2"))

        assertThat(response, containsString("is only available to its owner"))
        assertEquals(1, submissionRepository.count())
    }

    @Test
    fun `try to rebuild a submission with a student token`() {
        val submissionId = submissionFixtures.uploadProject("projectOK", "testJavaProj", STUDENT_1)

        val response = callTool("rebuild_submission", """{"submissionId": $submissionId}""",
            getBearerToken("student1", "ROLE_STUDENT"))

        assertThat(response, containsString("Only teachers can rebuild submissions"))
        assertEquals(1, submissionRepository.count())
    }

    @Test
    fun `try to rebuild a submission that doesn't exist`() {
        val response = callTool("rebuild_submission", """{"submissionId": 999}""", getBearerToken("teacher1"))

        assertThat(response, containsString("Submission with ID 999 not found"))
    }
}
