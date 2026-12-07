package io.github.dvchinx.countersign.springai.annotation.misplaced;

import io.github.dvchinx.countersign.springai.annotation.ToolPolicy;

/** Test fixture: {@code @ToolPolicy} on a method that is not a tool, which would silently bind nothing. */
public class MisplacedToolPolicy {

    @ToolPolicy(id = "transfers-need-approval")
    public String send() {
        return "nothing guards me";
    }
}
