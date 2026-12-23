package com.hyperos.fcm.patcher;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Runs many {@code content} commands in one process. Starting that tool costs about a second of CPU
 * time per call, which the first channel sync of a device would pay thousands of times.
 *
 * <p>CLASSPATH must contain /system/framework/content.jar next to this class. Every line on stdin is
 * one command with its arguments separated by tabs; every command answers with one line on stdout, 1
 * (it returned a result) or 0. Gives up after {@value #GIVE_UP_AFTER} failures in a row: the
 * provider is down then.
 */
public final class ContentBatch {
    private static final int GIVE_UP_AFTER = 6;

    private ContentBatch() {}

    public static void main(String[] args) throws Exception {
        Method content = Class.forName("com.android.commands.content.Content")
                .getMethod("main", String[].class);
        PrintStream out = System.out;
        ByteArrayOutputStream answer = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(answer, true, "UTF-8");
        System.setOut(capture);
        System.setErr(capture);
        BufferedReader in =
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        int failures = 0;
        for (String line; failures < GIVE_UP_AFTER && (line = in.readLine()) != null; ) {
            answer.reset();
            boolean ok;
            try {
                content.invoke(null, (Object) line.split("\t", -1));
                ok = succeeded(answer.toString("UTF-8"));
            } catch (Exception e) {
                ok = false;
            }
            failures = ok ? 0 : failures + 1;
            out.println(ok ? "1" : "0");
            out.flush();
        }
        Runtime.getRuntime().halt(0);
    }

    /** The tool reports provider errors as text and never through its exit code. */
    static boolean succeeded(String answer) {
        return answer.contains("Result:") && !answer.contains("Exception")
                && !answer.contains("Error while accessing provider");
    }
}
