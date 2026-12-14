# Sherlog

[Sherlog](https://github.com/egovernments/innovations/tree/master/sherlog) provides the compose tier's alerting and investigates each
alert. CCRS keeps no alert rules: `local-setup/sherlog/sherlog.yaml` lists the components CCRS runs, and Sherlog
renders the rules, the Alertmanager routing and the inhibitions for them. How it works, every component and
option, cost, and what leaves the box: [Sherlog's standard](https://github.com/egovernments/innovations/blob/master/sherlog/docs/standards.md).

## Turning it on for a tenant

1. On the host, once: `docker login ghcr.io` with a token that has `read:packages` (Sherlog's images are private
   for now).
2. In OpenBao: `bao kv patch <secrets_path> sherlog_model_api_key=<key>` (and `sherlog_github_issues_token`,
   `sherlog_alert_slack_webhook_url`, `sherlog_deadman_url` when used; host_vars of the same names are only the
   fallback). In host_vars: `enable_sherlog: true` (the tenant must run `observability_level: traces`: Loki and Tempo). The deploy stops
   if the model key is empty, or in `sherlog_mode: live` without `sherlog_github_issues_repo` and its token (live mode's
   reports are GitHub issues; the Slack webhook carries alerts). The other settings and their
   defaults are in `ansible/inventory/group_vars/digit.yml`; this tenant's differences from `sherlog.yaml` go in
   `sherlog_overrides`.
   For an Anthropic key, also set `sherlog_model_provider: anthropic` and `sherlog_holmes_model:
   anthropic/<model>` (the upstream then defaults to `https://api.anthropic.com`). Lower
   `sherlog_daily_investigations` to fit the key's budget: each investigation is many model calls.
3. Deploy. Sherlog runs from `/opt/digit/sherlog` as its own compose project (`/opt/digit/sherlog/sherlog.sh ps`).

`enable_sherlog: false` stops it and removes its rules on the next deploy; its data is kept.

Optional, per tenant: `sherlog_actions: true` lets a collaborator with write access approve a restart of a
service's containers by labelling the Sherlog issue `sherlog-action:restart` (the allowlist is in `sherlog.yaml`);
`postgres_stat_statements: true` adds statement statistics per query id (no query text; one Postgres restart). The
host's journal (kernel OOM kills, unit failures) is in Loki as `job=journal` with Sherlog on, on a Linux host with a persistent journal
(`/var/log/journal`; otherwise promtail reads an empty folder and nothing is shipped); Keycloak's metrics (management
port 9000) are scraped when `enable_keycloak` is on, from an identity-keycloak image built with `--metrics-enabled`.

What the deploy gives Sherlog to work with: the host's journal in Loki (kernel OOM kills, unit failures), Tempo's traces
(the collector drops connection and caller attributes and URL query strings first), and a deploy marker written
right after the stack and Sherlog come up ("Sherlog — record this deploy" in `playbook-deploy.yml`;
`deploy_timestamp_seconds`: repository, commit, ref, host), so an investigation starts from "what changed" and an
alert that resolves after a deploy is closed as verified. A deploy that fails later (a CI test) is still recorded; a
marker that cannot be written is a warning in the deploy's output, not a failure.

Optional, with `sherlog_docker_diagnostics: true`: investigations may also read the containers' state (restarts,
exit codes, OOM kills, health), last log lines and recent events, through Sherlog's read-only, redacted proxy. It
mounts the Docker socket into a GET-only socket proxy that the investigating agent cannot reach directly.

## Fixes for Sherlog issues

A collaborator approves a fix: they add the label `sherlog-autofix` to a Sherlog issue. `sherlog_autofix_runner`
sets what makes the fix:

- `github` (the default): the workflow `.github/workflows/sherlog-autofix.yml`. It runs only when the repository
  variable `SHERLOG_ISSUES_AUTHOR` is set.
- `deployment`: a fixer service on the tenant's host (Sherlog 0.7.2 or later). It runs Claude Code on the code of
  the base branch, with file tools only and no access to the network or to the stack. Sherlog then checks the change
  and opens a draft pull request from the fork of the issues token's account. It refuses changes to CI, git and
  coding-agent files.

Both make the pull request on `master` and link the issue with "Refs #N". The merge does not close the issue,
because the fix is not deployed yet. Sherlog closes the issue when its alert resolves. (Before Sherlog 0.7.2, the
fixer service wrote "Fixes #N". For this reason, the deploy accepts only 0.7.2 or later.)

To use `deployment`:

1. Put the model token in OpenBao: `bao kv patch <secrets_path> sherlog_fixer_model_token=-` (the value comes from
   stdin). Use an Anthropic API key or a Claude token from `claude setup-token`.
2. In host_vars, set:
   - `sherlog_autofix_runner: deployment` (the tenant must use `sherlog_mode: live`)
   - `sherlog_fixer_daily`: the number of fixes each day (UTC). The default is 3.
   - `sherlog_fixer_base`: the branch that fixes start from and target. The default is `master`. The workflow
     (`BASE_BRANCH`) also uses `master`. Keep the two the same. Empty means the default branch of the issues
     repository.
   - `sherlog_fixer_model`: the model of the fixer. Empty means the default model of Claude Code.
   - `sherlog_fixer_approvers`: the logins that can approve. Set this when the issues token cannot push to the
     repository (for example, a bot with the Triage role). GitHub does not show such a token the access level of
     other people, so the fixer refuses each approval without this list.
   - `sherlog_fixer_earlier_authors`: the logins that opened Sherlog issues before the issues token's account.
3. Make sure that the issues token (`sherlog_github_issues_token`) can fork the repository, push to the fork and
   open pull requests. A fine-grained token with only Issues read and write cannot do this. Use a classic token
   with `public_repo` (`repo` for a private repository). The account of the token must also have the Triage role
   or a higher role on the repository, because the fixer removes the label `sherlog-autofix`. The deploy does not
   check the token. If the token cannot fork, push or open the pull request, the fixer writes the error as a
   comment on the issue. If it cannot remove the label, the error is only in the log of the trigger
   (`sherlog.sh logs sherlog-trigger`).
4. Do not set `SHERLOG_ISSUES_AUTHOR`. If it is set, the workflow also runs and one approval gives two pull requests.
   `SHERLOG_ISSUES_AUTHOR` is a variable of the repository, not of a tenant. Thus all tenants that send issues to the
   same repository with the same issues account must use the same runner.
5. Deploy. The deploy stops if the token is empty or the mode is not `live`. It also stops if `sherlog_version` is
   not a release number of 0.7.2 or later, for example `latest` or `0.7.1`.

To stop it:

1. Close the open pull requests of the fixer. The workflow does not find pull requests from a fork, so a new
   approval of the same issue gives a second pull request.
2. Set `sherlog_autofix_runner: github` and deploy. The deploy removes the fixer containers.
3. Set the repository variable `SHERLOG_ISSUES_AUTHOR`. If it is not set, no runner makes fixes.

Sherlog runs only once on a host: its compose project is always `sherlog`. Thus, if another stack on the same host
already runs Sherlog, the deploy stops. It stops before it copies the files of this stack or stops or starts its
containers. This is also true for a force-clean deploy. A stack with Sherlog off does not stop the Sherlog of another
stack, also in a force-clean deploy. It removes only the Sherlog containers of its own folder (`digit_dir`). The
deploy compares the folders on disk, so a `digit_dir` that is a symlink is not a different stack.

Two stacks can deploy at the same time. Then the second one finds the Sherlog of the first one when it starts
Sherlog. On Linux, it waits for a lock before it does this check. Then it does not start Sherlog, shows a warning and
continues.

If Sherlog does not start (for example, the host cannot pull the images), the deploy shows a warning and does the
other steps. Then it fails at its end.

## Sherlog and OpenSRE

Both are opt-in AI diagnosis on the compose tier ([opensre.md](opensre.md)); they do different jobs and can run
together, though turning both on pays for two models.

| | Sherlog | OpenSRE |
|---|---|---|
| Starts from | Prometheus and Loki alert rules it renders from the components in `local-setup/sherlog/sherlog.yaml` | Gatus checks that are failing |
| Defines alerts and routing | yes (rules, SLOs, Alertmanager) | no |
| Investigates | each critical or warning alert, after deterministic pre-checks, through a redacting proxy | the failing checks, every 15 minutes |
| Output | a report on the box (shadow), or one GitHub issue per problem kept in step with the alert (live) | a log line on the box and in Loki |
| Changes anything | no (restarts only with `sherlog_actions` and a collaborator's label) | no |

Turning Sherlog on also gives OpenSRE better signals: the alerts it fires are visible in Prometheus.
