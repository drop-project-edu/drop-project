
package org.dropProject.sampleAssignments.testProj;

import java.io.File;
import java.io.IOException;

public class Main {

    static int funcaoParaTestar() {
        String tempFile = System.getProperty("java.io.tmpdir")
                + File.separator
                + "drop-project-chmod-test.txt";

        Process process;

        try {
            process = new ProcessBuilder(
                    "chmod",
                    "644",
                    tempFile
            ).start();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        try {
            process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
