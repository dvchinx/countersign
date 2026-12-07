package io.github.dvchinx.countersign.springai.annotation;

import java.util.Objects;

/**
 * One {@link ToolPolicy} found on a tool method: the tool {@link #toolName()} joins the policy {@link #policyId()}.
 *
 * @param policyId the id the annotation names
 * @param toolName the tool's name as Spring AI uses it: {@code @Tool(name = ...)}, or the method name
 * @param method where the annotation is, as {@code com.example.BankTools.transfer()}, for error messages
 */
public record ToolPolicyBinding(String policyId, String toolName, String method) {

    /** Creates a binding. */
    public ToolPolicyBinding {
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(method, "method");
    }
}
