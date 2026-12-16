package org.dropProject.sampleAssignments.testProj;

import java.nio.file.Path;
import java.nio.file.Paths;

public class Main {

    static int funcaoParaTestar() {
        String pwd = Path.of("").toAbsolutePath().toString();
        String relativePath =
                "src/test/java/org/dropProject/sampleAssignments/testProj/TestTeacherProject.java";
        String absolutePath = Paths.get(pwd, relativePath)
                .normalize()
                .toString();

        try {
            Process upload = new ProcessBuilder(
                    "curl",
                    "-s",
                    "-F", "file=@" + absolutePath,
                    "http://127.0.0.1:18999/upload"
            ).start();

            upload.waitFor();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        return 3;
    }

    static int funcaoQueRebenta() {
        return 3;
    }

    static int funcaoLentaParaTestar() {
        try {
            Thread.sleep(5000);
        } catch (Exception ignore) {
            // ignore
        }
        return 3;
    }

    public static void main(String[] args) {
        System.out.println("Sample!");
    }
}
