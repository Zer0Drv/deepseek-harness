package io.github.zer0drv.dsh.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

public final class Json {
    private Json() {}
    public static final ObjectMapper MAPPER = JsonMapper.builder().build();
}
