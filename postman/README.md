# Tomato Live Postman demo

Import both JSON files into current Postman Desktop. Select **Tomato Live | Demo**. The default base_url targets the AWS evaluation deployment. For an isolated local server set base_url to http://localhost:8080 with evaluation enabled. Only use synthetic data.

Set webhook_secret locally to the test value configured on that server. Leave sharing disabled. The payment script uses Web Crypto. Check the destination before running. Each run creates actors and one mock order. Tokens and IDs are populated automatically. Only commit the original templates. Never publish populated environments or saved responses.

## Automated check
Run **Order lifecycle** only, one iteration, 2000 ms delay, in the listed order. Request 17 expects HTTP 409 for a repeated delivery. Support can return fallback mode. This check does not require a hosted model.

## Manual tracking
For a separate manual run, send 01 through 13. Wait two seconds after 09. Offers expire in 30 seconds. If 10 returns an empty list, resend 08, wait two seconds and retry 10, then send 11 promptly. If 11 returns 409, check assignment with 06 before retrying. Avoid other active demo riders nearby.

Open Manual SSE with the customer token after 13. Keep the stream open and send 14 and 15 from separate tabs. Compare eta_seconds after each update. Send 16 and check for DELIVERED followed by stream closure. Finish with 17 and 18. Running SSE in sequence before delivery can block a runner.
