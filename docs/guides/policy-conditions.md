# Writing policy conditions

A policy's `when` decides which calls the policy applies to. It is an expression over the tool call:

```yaml
countersign:
  policies:
    - id: transfers-need-approval
      tools: ["payments_transfer"]
      when: "#args['amount'] > 1000"
      decision: require-approval
```

Conditions are written in [SpEL](https://docs.spring.io/spring-framework/reference/core/expressions.html), the Spring
Expression Language, but they run in a sandbox that only lets them read the call. If you know SpEL from `@Value` or
`@PreAuthorize`, read [What is not allowed](#what-is-not-allowed) first: some habits do not carry over.

A redaction rule's `when` follows the same rules.

- [What a condition can read](#what-a-condition-can-read)
- [What is not allowed](#what-is-not-allowed)
- [Missing arguments](#missing-arguments)
- [Checking text](#checking-text)
- [When a condition fails](#when-a-condition-fails)
- [Which policy decides](#which-policy-decides)
- [Cookbook](#cookbook)

## What a condition can read

| Variable | What it is |
|---|---|
| `#args` | The arguments the model proposed, as a map. Read one with `#args['amount']`. |
| `#tool` | The tool's name, as the model sees it. |
| `#principal` | Who the agent acts for, or `null` if unknown. |
| `#conversationId` | The conversation, or `null` if unknown. |

Argument values keep their JSON shape:

| JSON | In the expression | Example |
|---|---|---|
| number | `BigDecimal`, so comparisons are exact | `#args['amount'] > 1000.50` |
| string | `String` | `#args['currency'] == 'EUR'` |
| `true`, `false` | `Boolean` | `#args['urgent'] == true` |
| object | map | `#args['customer']['country'] == 'CO'` |
| array | list | `#args['recipients'][0] == 'ana@example.com'` |
| `null`, or not sent | `null` | `#args['memo'] == null` |

Always read arguments with brackets and quotes. `#args.amount` does not work.

A whole number above 2147483647 needs an `L`: `#args['amount'] > 3000000000L`. Without it, the application does not
start.

A misspelled variable is not an error in SpEL: it is `null`. `#principle == null` is always true, so check the names.

## What is not allowed

| Not allowed | Example |
|---|---|
| Type references | `T(java.lang.Runtime).getRuntime()` |
| Constructors | `new java.io.File('/etc/passwd')` |
| Bean references | `@accountService` |
| Method calls, even on strings and lists | `#args['to'].toLowerCase()`, `#args['recipients'].size()` |
| Assignment | `#args['amount'] = 0` |

Policies come from configuration, so an expression must only *read* the call: whoever can edit a policy must not be able
to run code in your application.

These expressions parse, so they do not stop startup. They fail on the first call that reaches them, and that call is
denied. Test a new condition with a real call, or try it in [monitor mode](../../README.md#configuration) first.

If a rule needs more than an expression can do, write it in Java: define a `Policy` bean with your own `Condition`.

## Missing arguments

The model chooses the arguments, so any of them can be missing. What happens then depends on the operator:

| Expression, when `amount` was not sent | Result |
|---|---|
| `#args['amount'] == null` | true |
| `#args['amount'] > 1000` | false |
| `#args['amount'] <= 1000` | **true**: SpEL orders `null` before every number |
| `#args['amount'] matches '[0-9]+'` | fails, so the call is denied |

The third row matters most in an `allow` policy. This one also allows a call with no amount at all:

```text
when: "#args['amount'] <= 1000"                                      # wrong in an allow policy
when: "#args['amount'] != null and #args['amount'] <= 1000"          # right
```

Reading inside an object that was not sent fails too. Use `?.` to get `null` instead:

```text
#args['customer']?.['country'] == 'CO'
```

## Checking text

With no method calls, `matches` does the work of `contains`, `startsWith` and `equalsIgnoreCase`. It takes a Java
regular expression and must match the **whole** text:

| To check that the text | Write |
|---|---|
| contains a word | `#args['query'] matches '(?is).*\bdrop\b.*'` |
| starts with something | `#args['path'] matches '(?s)/public/.*'` |
| is equal, ignoring case | `#args['currency'] matches '(?i)eur'` |

- **`(?i)`** ignores case.
- **`(?s)`** lets `.` match line breaks. Without it, `.*` stops at the end of a line, and a model gets past
  `(?i).*\bdrop\b.*` by writing its SQL on two lines. Use it whenever the pattern has a `.`.
- In a double-quoted YAML string, write each backslash twice: `"#args['query'] matches '(?is).*\\bdrop\\b.*'"`.
- The left side must not be `null`. `#principal matches '...'` fails, and denies the call, when nobody is signed in.
- Keep patterns simple. They run on text the model wrote, and the call waits for them.

Prefer a condition that describes what is allowed to one that lists what is forbidden. There is always one more way to
write the forbidden thing.

## When a condition fails

Conditions fail closed:

| What happens | Result |
|---|---|
| The expression does not parse | The application does not start, and the message names the property |
| The expression throws, or uses something that is not allowed | The call is denied |
| The result is not `true` or `false` | The call is denied |

Ordering different types also throws: `#args['amount'] > 1000` denies the call when the model sends `"5000"` as text.
Equality does not: `"5000" == 5000` is simply false.

When a condition throws or does not return a boolean, the receipt has `"basis": "EVALUATION_FAILED"` and the id of the
policy that failed, and the log has a warning. Later policies are not tried, because one of them could allow a call that
the broken policy was meant to block. The one exception is a policy in monitor mode: its failure is recorded, and it
does not block the call.

## Which policy decides

Policies are checked by `priority`, lowest first, and in the order listed when it is the same. The first one whose
`tools` and `when` both match decides. If none matches, `countersign.default-decision` applies (`deny`).

So put the narrow rules first and the broad ones after them. `@RequiresApproval` is not part of this order: it applies
to every call of its tool and can only make the decision stricter. See [Configuration](../../README.md#configuration)
for every property.

## Cookbook

Each example is complete and is tested as written. They assume the default decision, `deny`.

### Allow small amounts, ask for the rest

The `allow` is narrow and everything else needs a person, including a call with no amount or a negative one.

```yaml
countersign:
  policies:
    - id: small-transfers
      tools: ["payments_transfer"]
      when: "#args['amount'] != null and #args['amount'] > 0 and #args['amount'] <= 1000"
      decision: allow
    - id: other-transfers
      tools: ["payments_transfer"]
      decision: require-approval
      reason: "This transfer needs a second person"
```

### Block destructive SQL

```yaml
countersign:
  policies:
    - id: no-destructive-sql
      tools: ["db_*"]
      when: "#args['query'] matches '(?is).*\\b(drop|truncate|delete|alter|update|insert)\\b.*'"
      decision: deny
      reason: "Agents can only read from the database"
    - id: sql-reads
      tools: ["db_*"]
      when: "#args['query'] matches '(?is)\\s*select\\b.*'"
      decision: allow
```

A regular expression does not understand SQL: this also blocks a `SELECT` that mentions the word "update", and it cannot
know that a function has side effects. Use it as a second barrier, and give the tool a database user that can only read.

### Only some people

```yaml
countersign:
  policies:
    - id: refunds-by-support-leads
      tools: ["payments_refund"]
      when: "#principal == 'alice' or #principal == 'bob'"
      decision: allow
```

`==` is safe when nobody is signed in: `null` is not equal to any name, so the default `deny` applies.

### Refuse a call that leaves out an argument

Some tools treat a missing argument as "everything". Refuse the call, with a reason the model can act on:

```yaml
countersign:
  policies:
    - id: export-needs-an-account
      tools: ["reports_export"]
      when: "#args['account'] == null or #args['account'] matches '\\s*'"
      decision: deny
      reason: "Say which account to export"
    - id: exports
      tools: ["reports_export"]
      decision: allow
```

### Only email your own domain

```yaml
countersign:
  policies:
    - id: internal-email
      tools: ["mail_send"]
      when: "#args['to'] != null and #args['to'] matches '(?i)[a-z0-9._+-]+@example\\.com'"
      decision: allow
    - id: other-email
      tools: ["mail_send"]
      decision: require-approval
      reason: "This goes outside the company"
```

The pattern lists the characters an address may have. With `.*@example\.com`, the text
`someone@evil.test,ana@example.com` would pass.

### Check every item of a list

`.?[...]` keeps the items that meet a condition, and `#this` is the item. This allows the call when no recipient is left
after removing the good ones:

```yaml
countersign:
  policies:
    - id: internal-recipients
      tools: ["mail_send_many"]
      when: >-
        #args['recipients'] != null and #args['recipients'] != {}
        and #args['recipients'].?[!(#this matches '(?i)[a-z0-9._+-]+@example\.com')] == {}
      decision: allow
```

`{}` is an empty list. In a YAML block (`>-`), backslashes are not doubled.

### Read inside an object

```yaml
countersign:
  policies:
    - id: domestic-shipping
      tools: ["orders_ship"]
      when: "#args['address']?.['country'] == 'CO'"
      decision: allow
```

### Choose tools with a glob, and use a condition for the exception

`tools` says which tools a policy covers. It is easier to read than a condition on `#tool`, so keep `#tool` for
exceptions:

```yaml
countersign:
  policies:
    - id: file-changes-need-approval
      tools: ["files_*"]
      when: "#tool != 'files_read' and #tool != 'files_list'"
      decision: require-approval
    - id: file-reads
      tools: ["files_*"]
      decision: allow
```

A new `files_*` tool needs approval until you say otherwise.
