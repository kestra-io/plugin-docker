package io.kestra.plugin.docker;

public final class ShellQuote {
    private ShellQuote() {
    }

    public static String quote(String argument) {
        return "'" + argument.replace("'", "'\\''") + "'";
    }
}
