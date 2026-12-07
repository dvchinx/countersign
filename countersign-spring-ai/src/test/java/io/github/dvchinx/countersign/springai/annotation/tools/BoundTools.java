package io.github.dvchinx.countersign.springai.annotation.tools;

import io.github.dvchinx.countersign.springai.annotation.ToolPolicy;
import java.math.BigDecimal;
import org.springframework.ai.tool.annotation.Tool;

/** Test fixture: tools bound to configured policies, as an application would annotate them. */
public class BoundTools {

    @Tool(name = "payments.send", description = "Send money")
    @ToolPolicy(id = "transfers-need-approval")
    public String send(String to, BigDecimal amount) {
        return "Sent " + amount + " to " + to;
    }

    @Tool(name = "payments.send", description = "Send money in a currency")
    @ToolPolicy(id = "transfers-need-approval")
    public String send(String to, BigDecimal amount, String currency) {
        return "Sent " + amount + " " + currency + " to " + to;
    }

    @Tool(description = "Schedule a transfer")
    @ToolPolicy(id = "transfers-need-approval")
    @ToolPolicy(id = "office-hours")
    public String scheduleTransfer(String to, BigDecimal amount) {
        return "Scheduled " + amount + " to " + to;
    }

    @Tool(name = "payments.history", description = "List past transfers")
    public String history(String account) {
        return "[]";
    }
}
