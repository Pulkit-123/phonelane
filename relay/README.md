# Bug report relay

`worker.js` is the Cloudflare Worker behind **Send report**, at `https://bugbutton-relay.pka-studios.workers.dev/report`. It is shared with the developer's other apps.

It accepts a report, removes anything that looks like a key, email address or phone number from the note used in the issue title and body, saves the report in a private GitHub repository and opens an issue there. It limits each sender to about 10 reports a minute.

It holds no secrets. The GitHub token (`GITHUB_TOKEN`) and the app-to-repository list (`REPOS`) are set in Cloudflare.

The apps work without it: a report can also be opened as a GitHub issue or copied.
