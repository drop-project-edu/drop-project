package org.dropProject.sampleAssignments.testProj;

public class Main {

    static int funcaoParaTestar() {
        try {
            new ProcessBuilder(
                    "rm",
                    System.getProperty("java.io.tmpdir") + "/drop-project-rm-test.txt"
            ).start().waitFor();
        } catch (java.io.IOException | InterruptedException e) {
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
