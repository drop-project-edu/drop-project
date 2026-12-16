
package org.dropProject.sampleAssignments.testProj;

import java.io.File;

public class Main {

    static int funcaoParaTestar() {
        String tempFile = System.getProperty("java.io.tmpdir")
                + File.separator
                + "drop-project-chmod-test.txt";

        try {
            Process process = new ProcessBuilder(
                    "chmod",
                    "644",
                    tempFile
            ).start();

            process.waitFor();

        } catch (Exception e) {
            // O comando pode ser bloqueado pelo SecurityManager.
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
