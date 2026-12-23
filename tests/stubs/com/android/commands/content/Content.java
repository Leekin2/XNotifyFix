package com.android.commands.content;

/** Test double of the platform's content tool: like the real one it reports provider errors as text only. */
public class Content {
    public static void main(String[] args) {
        switch (args[args.length - 1]) {
            case "dead":
                System.err.println("Error while accessing provider:statusbar.notification");
                return;
            case "remote":
                System.out.println("Result: null");
                System.err.println("java.lang.SecurityException: denied");
                return;
            case "usage":
                System.err.println("[ERROR] Unsupported argument");
                return;
            case "throw":
                throw new IllegalStateException("boom");
            default:
                if (args.length == 3 && "two  words | #".equals(args[1])) System.out.println("Result: Bundle[{}]");
        }
    }
}
