/*-
 * ========================LICENSE_START=================================
 * DropProject
 * %%
 * Copyright (C) 2019 - 2021 Pedro Alves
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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipServiceTests {

    val zipper = ZipService()

    /**
     * Tested functions: ZipService.createZipFromFolder() and ZipService.unzip().
     *
     * Scenario: a ZIP file is first created by compressing a .text file. Afterwards, the resulting ZIP file
     * is unzipped and we check if the decompressed file has the same contents that the original file had.
     */
    @Test
    fun `zip and unzip`()  {
        val zipCreationTime = System.currentTimeMillis()
        val temDirectory = File(System.getProperty("java.io.tmpdir"))
        val subDirectory = File(temDirectory, "to-zip-" + zipCreationTime)
        val zippedFilename = "zipped-file-" + zipCreationTime + "-"

        // first, test the zipping process
        subDirectory.mkdir();
        val fileToZip = File(subDirectory, "file-to-zip-" + zipCreationTime + ".txt")
        fileToZip.createNewFile()
        fileToZip.writeText("This is a unit test of the Drop Project... project.")
        val zippedFile = zipper.createZipFromFolder(zippedFilename, subDirectory)

        // second, test the unzipping process
        val fileToUnzip = File(temDirectory, zippedFile.name)
        val unzippedFolder = zipper.unzip(fileToUnzip.toPath(), "file-to-zip-" + zipCreationTime + ".txt")
        val files = unzippedFolder.listFiles()

        val expectedFileName = "file-to-zip-" + zipCreationTime + ".txt"
        assert(expectedFileName == files.get(0).name);
        assert(1 == files.get(0).readLines().size)
        assert("This is a unit test of the Drop Project... project." == files.get(0).readLines().get(0))

        // clean-up
        fileToZip.delete()
        fileToUnzip.delete()
    }

    @TempDir
    lateinit var tempFolder: File

    private fun entriesOf(zipFile: File): List<String> =
        java.util.zip.ZipFile(zipFile).use { zip -> zip.entries().toList().map { it.name } }

    /**
     * A project with IntelliJ's metadata at its root and in a sub-folder, plus the files that must be kept, among them
     * some whose names only resemble the metadata's.
     */
    private fun projectWithIdeMetadata(): File {
        val project = File(tempFolder, "project")
        listOf(".idea/misc.xml", "project.iml", "module/.idea/workspace.xml", "module/module.iml",
            "src/Main.java", "AUTHORS.txt", "my.idea.txt", "iml.txt").forEach {
            val file = File(project, it)
            file.parentFile.mkdirs()
            file.writeText(it)
        }
        return project
    }

    @Test
    fun `creating a zip from a folder leaves out intellij's metadata at any level`() {

        val zipFile = zipper.createZipFromFolder("project", projectWithIdeMetadata())
        try {
            assertEquals(listOf("AUTHORS.txt", "iml.txt", "module/", "my.idea.txt", "src/", "src/Main.java"),
                entriesOf(zipFile).sorted())
        } finally {
            zipFile.delete()
        }
    }

    @Test
    fun `a zip without intellij's metadata is kept as is`() {

        val zipFile = File(tempFolder, "original.zip")
        ZipOutputStream(zipFile.outputStream()).use { zipOut ->
            zipOut.putNextEntry(ZipEntry("project/src/Main.java"))
            zipOut.write("class Main {}".toByteArray())
            zipOut.closeEntry()
        }

        assertEquals(zipFile, zipper.withoutIdeMetadata(zipFile))
    }

    @Test
    fun `a zip with intellij's metadata is copied without it, keeping every other entry`() {

        // as students usually zip their project: inside a root folder, with the metadata of their IDE
        val zipFile = File(tempFolder, "original.zip")
        val entries = mapOf(
            "project/.idea/" to null, "project/.idea/misc.xml" to "<project />", "project/project.iml" to "<module />",
            "project/src/Main.java" to "class Main {}", "project/AUTHORS.txt" to "a1;Student")
        ZipOutputStream(zipFile.outputStream()).use { zipOut ->
            entries.forEach { (name, content) ->
                zipOut.putNextEntry(ZipEntry(name))
                content?.let { zipOut.write(it.toByteArray()) }
                zipOut.closeEntry()
            }
        }

        val filteredZipFile = zipper.withoutIdeMetadata(zipFile)
        try {
            assertNotEquals(zipFile, filteredZipFile)
            assertEquals(listOf("project/AUTHORS.txt", "project/src/Main.java"), entriesOf(filteredZipFile).sorted())
            java.util.zip.ZipFile(filteredZipFile).use { zip ->
                assertEquals("class Main {}",
                    zip.getInputStream(zip.getEntry("project/src/Main.java")).readBytes().decodeToString())
            }
            assertEquals(5, entriesOf(zipFile).size, "the original zip must not be changed")
        } finally {
            filteredZipFile.delete()
        }
    }

}
