package com.synsenetwork.vanadium.live;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.Writer;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/** How the fixtures write a measured row, by column, to their CSV files, results and the log. */
public final class FixtureOutput {
    private FixtureOutput() {
    }

    /** Appends a line. Unlike with {@code PrintWriter}, the writer's errors throw. */
    public static void line(Writer writer, String text) throws IOException {
        writer.append(text).append('\n');
    }

    /** One cell: blank for null, a double to three decimals, anything else as its text. */
    public static String format(@Nullable Object value) {
        return switch (value) {
            case null -> "";
            case Double number -> String.format(Locale.ROOT, "%.3f", number);
            default -> value.toString();
        };
    }

    public static String csv(Collection<? extends @Nullable Object> cells) {
        StringJoiner line = new StringJoiner(",");
        for (Object cell : cells) {
            line.add(format(cell));
        }
        return line.toString();
    }

    /** {@code column=value} for each column. */
    public static String log(Map<String, ? extends @Nullable Object> row) {
        StringJoiner line = new StringJoiner(" ");
        row.forEach((column, value) -> line.add(column + "=" + format(value)));
        return line.toString();
    }

    public static JsonObject json(Map<String, ? extends @Nullable Object> row) {
        JsonObject json = new JsonObject();
        row.forEach((column, value) -> {
            switch (value) {
                case null -> json.add(column, JsonNull.INSTANCE);
                case Number number -> json.addProperty(column, number);
                case Boolean flag -> json.addProperty(column, flag);
                default -> json.addProperty(column, value.toString());
            }
        });
        return json;
    }
}
