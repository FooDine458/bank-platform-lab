package com.bankplatform.payments;

import com.bankplatform.payments.account.Account;
import com.bankplatform.payments.account.AccountRepository;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Serves a small HTML landing page at the root path.
 *
 * why: the API is meant to be looked at, not just called. Before this, opening
 * http://localhost:8080/ in a browser produced Spring's Whitelabel 404 — a dead
 * end that looks like a broken app to anyone demoing it. The real contract stays
 * under /api/v1 and the actuators, so nothing in docs/contracts.md changes: this
 * page only links to endpoints that already exist, and it renders the balances
 * live from the database so what you see is the current state.
 */
@RestController
public class HomeController {

    private final AccountRepository accountRepository;

    public HomeController(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    public String index() {
        StringBuilder rows = new StringBuilder();
        for (Account account : accountRepository.findAll()) {
            String number = escape(account.getAccountNumber());
            rows.append("""
                            <tr>
                              <td class="mono">%s</td>
                              <td>%s</td>
                              <td class="mono num">%s %s</td>
                              <td class="links">
                                <a href="/api/v1/accounts/%s/balance">balance</a>
                                <a href="/api/v1/accounts/%s/transactions">history</a>
                              </td>
                            </tr>
                            """.formatted(
                    number,
                    escape(account.getAccountName()),
                    account.getBalance().toPlainString(),
                    escape(account.getCurrency()),
                    number,
                    number));
        }

        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>payment-api &middot; bank-platform-lab</title>
                  <style>
                    :root { color-scheme: light dark; }
                    body { font: 15px/1.6 ui-sans-serif, system-ui, sans-serif;
                           margin: 0; padding: 2.5rem 1.25rem; }
                    main { max-width: 46rem; margin: 0 auto; }
                    h1 { font-size: 1.4rem; margin: 0 0 .25rem; letter-spacing: -.01em; }
                    .sub { opacity: .65; margin: 0 0 2rem; }
                    h2 { font-size: .8rem; text-transform: uppercase; letter-spacing: .08em;
                         opacity: .6; margin: 2rem 0 .75rem; }
                    table { border-collapse: collapse; width: 100%; }
                    th, td { text-align: left; padding: .55rem .75rem;
                             border-bottom: 1px solid rgba(127,127,127,.25); }
                    th { font-size: .75rem; text-transform: uppercase; letter-spacing: .06em;
                         opacity: .55; }
                    .mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
                    .num { text-align: right; }
                    .links a { margin-left: .75rem; }
                    a { color: inherit; }
                    ul { padding-left: 1.1rem; margin: .25rem 0; }
                    li { margin: .3rem 0; }
                    code, pre { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
                    pre { background: rgba(127,127,127,.12); padding: .85rem 1rem;
                          border-radius: .5rem; overflow-x: auto; font-size: .85rem; }
                    .pill { display: inline-block; padding: .1rem .55rem; border-radius: 999px;
                            background: rgba(46,164,79,.18); color: #2ea44f;
                            font-size: .78rem; font-weight: 600; }
                  </style>
                </head>
                <body>
                  <main>
                    <h1>payment-api <span class="pill">UP</span></h1>
                    <p class="sub">bank-platform-lab &middot; small Spring Boot payment API
                      &middot; PostgreSQL &middot; Kubernetes</p>

                    <h2>Accounts</h2>
                    <table>
                      <thead>
                        <tr><th>Account</th><th>Name</th><th class="num">Balance</th><th></th></tr>
                      </thead>
                      <tbody>
                      {{ROWS}}
                      </tbody>
                    </table>

                    <h2>Transfers</h2>
                    <p>Writes go through <code>POST /api/v1/transfers</code>, so they need a client:</p>
                    <pre>curl -X POST http://localhost:8080/api/v1/transfers \\
  -H 'Content-Type: application/json' \\
  -d '{"fromAccount":"KHQR-0001","toAccount":"KHQR-0002",
       "amount":5.00,"reference":"DEMO-1"}'</pre>
                    <p>Then refresh the history link above &mdash; the audit row and both
                      balances change in one transaction.</p>

                    <h2>Operations</h2>
                    <ul>
                      <li><a href="/actuator/health">/actuator/health</a> &mdash; health summary</li>
                      <li><a href="/actuator/health/liveness">/actuator/health/liveness</a> &mdash;
                        Kubernetes liveness probe</li>
                      <li><a href="/actuator/health/readiness">/actuator/health/readiness</a> &mdash;
                        Kubernetes readiness probe</li>
                      <li><a href="/actuator/prometheus">/actuator/prometheus</a> &mdash;
                        Prometheus metrics</li>
                    </ul>
                  </main>
                </body>
                </html>
                """
                // why: replace(), not formatted(). The page's CSS contains
                // "width: 100%;", and a format string treats "%;" as a conversion
                // specifier — Java threw UnknownFormatConversionException
                // ("Conversion = ';'"), the IllegalArgumentException handler turned
                // it into a bare 400, and the landing page failed for every client.
                // A placeholder carries no such trap.
                .replace("{{ROWS}}", rows);
    }

    // why: account names come from the database, so anything rendered into HTML
    // is escaped rather than trusted — the same rule the API follows for input.
    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
