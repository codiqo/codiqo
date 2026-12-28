package io.codiqo.core.typescript;

import java.util.List;

import com.google.common.collect.Lists;

import lombok.Data;

/** one file as the reader process answers it: its units, or why it could not be parsed */
@Data
public class ReadFile {
    private String error;
    private List<ReadUnit> units = Lists.newArrayList();
}
