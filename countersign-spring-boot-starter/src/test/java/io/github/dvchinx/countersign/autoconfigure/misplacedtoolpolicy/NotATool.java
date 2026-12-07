package io.github.dvchinx.countersign.autoconfigure.misplacedtoolpolicy;

import io.github.dvchinx.countersign.springai.annotation.ToolPolicy;

/** {@code @ToolPolicy} on a method without {@code @Tool}: it would bind nothing, so startup must fail. */
public class NotATool {

    @ToolPolicy(id = "transfers-need-approval")
    public String send() {
        return "nothing guards me";
    }
}
