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

/**
 * IntelliJ's project metadata: the `.idea` folder and the `*.iml` module files. They point at the paths and JDKs of
 * the machine that created them, so a project that carries someone else's may fail to open in IntelliJ.
 *
 * It is left out of every project that Drop Project hands out (see [ZipService]), and also out of the comparison of a
 * defense with its base submission (see [SourceDiffService]), so that a student who downloads a submission and
 * submits it back is still submitting the same code.
 */
object IdeMetadata {

    private const val IDEA_FOLDER = ".idea"
    private const val MODULE_FILE_EXTENSION = ".iml"

    /**
     * Tells if [relativePath] (with either separator, and the trailing one of a folder being optional) is, or is
     * inside, IntelliJ's metadata, at any level of a project.
     */
    fun matches(relativePath: String): Boolean {
        val segments = relativePath.replace('\\', '/').trim('/').split('/')
        return segments.any { it == IDEA_FOLDER } || segments.last().endsWith(MODULE_FILE_EXTENSION)
    }
}
