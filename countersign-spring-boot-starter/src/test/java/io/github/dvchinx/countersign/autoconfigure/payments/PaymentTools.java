package io.github.dvchinx.countersign.autoconfigure.payments;

import io.github.dvchinx.countersign.springai.annotation.ToolPolicy;
import java.math.BigDecimal;
import org.springframework.ai.tool.annotation.Tool;

/**
 * Tools in the application's package, never registered as a bean. The transfer tool was renamed to
 * {@code payments.send} and is bound to its policy from the code. They count how often they really ran.
 */
public class PaymentTools {

    public int sends;
    public int histories;

    @Tool(name = "payments.send", description = "Send money to another account")
    @ToolPolicy(id = "transfers-need-approval")
    public String send(String to, BigDecimal amount) {
        sends++;
        return "Sent " + amount + " to " + to;
    }

    @Tool(name = "payments.history", description = "List past transfers")
    public String history(String account) {
        histories++;
        return "[]";
    }
}
