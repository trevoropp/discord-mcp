package dev.saseq.services;

import org.springframework.ai.tool.execution.ToolCallResultConverter;

import java.lang.reflect.Type;

/**
 * Returns a tool's text exactly as written. The default converter JSON-encodes it, which wraps
 * the text in quotes and turns every newline into two characters. Tools whose result is an image
 * need this (their base64 data must arrive untouched), and long text results are smaller and
 * easier to read with it.
 */
public class RawTextResult implements ToolCallResultConverter {

    @Override
    public String convert(Object result, Type returnType) {
        return result == null ? "" : String.valueOf(result);
    }
}
