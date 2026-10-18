package net.cumba.corej.editor.engine;

import java.io.InputStream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The engine speaks Jackson 2 ({@code com.fasterxml.jackson}); the web layer speaks Jackson 3
 * ({@code tools.jackson}, Spring Boot 4). Both live on the class path; a node crosses from one to
 * the other through its text — never by reference, or the MVC converter serialises the Jackson 2
 * node as a bean.
 */
public final class Json
{

    private static final JsonMapper JSON3 = JsonMapper.builder().build();

    private Json()
    {
    }


    /**
     * Copies a Jackson 2 node (the engine's) into a Jackson 3 tree (the web layer's) through its
     * JSON text; the result shares nothing with the argument.
     */
    public static JsonNode toJackson3(com.fasterxml.jackson.databind.JsonNode aNode)
    {
        return JSON3.readTree(aNode.toString());
    }


    /**
     * Parses JSON text into a Jackson 3 tree; malformed text surfaces as Jackson 3's unchecked
     * {@code JacksonException}.
     */
    public static JsonNode parse(String aJson)
    {
        return JSON3.readTree(aJson);
    }


    /**
     * The value serialised to JSON text with Jackson 3; a value it cannot serialise surfaces as
     * Jackson 3's unchecked {@code JacksonException}.
     */
    public static String write(Object aValue)
    {
        return JSON3.writeValueAsString(aValue);
    }


    /**
     * Binds JSON text to {@code aType} with Jackson 3; malformed or mismatched input surfaces as
     * Jackson 3's unchecked {@code JacksonException}.
     */
    public static <T> T read(String aJson, Class<T> aType)
    {
        return JSON3.readValue(aJson, aType);
    }


    /** Reads from a stream (a worker's report, without an intermediate String copy). */
    public static <T> T read(InputStream aJson, Class<T> aType)
    {
        return JSON3.readValue(aJson, aType);
    }


    /** The value as UTF-8 JSON bytes (a worker's job, written straight to its stdin). */
    public static byte[] writeBytes(Object aValue)
    {
        return JSON3.writeValueAsBytes(aValue);
    }
}
