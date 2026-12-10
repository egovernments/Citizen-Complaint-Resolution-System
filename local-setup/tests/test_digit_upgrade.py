import json
import io
import os
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from pathlib import Path
from dataclasses import asdict
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "local-setup/scripts"))

from digit_upgrade import analyse, cli, deploy, mdms, merge, render  # noqa: E402
from digit_upgrade.common import NeedsOperator, UpgradeError, run  # noqa: E402
from digit_upgrade.redaction import (  # noqa: E402
    REDACTED, Redactor, RestoreError, Sources, compare_secret_fields, is_secret_key, is_secret_value,
    restore, secret_fields,
)
from digit_upgrade.trees import leaks, prepare  # noqa: E402


def write(root: Path, rel: str, text: str) -> Path:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


class TempDirCase(unittest.TestCase):
    def setUp(self):
        self._temp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._temp.name)

    def tearDown(self):
        self._temp.cleanup()


class SecretDetectionTests(unittest.TestCase):
    def test_keys(self):
        for key in ("PASSWORD", "db_password", "api-key", "API_KEY", "client_secret", "UNSEAL_KEY"):
            self.assertTrue(is_secret_key(key), key)
        for key in ("password_file", "secret_name", "token_url", "TOKEN_ENABLED", "service"):
            self.assertFalse(is_secret_key(key), key)

    def test_values(self):
        self.assertTrue(is_secret_value("hunter2-long"))
        for value in ("", "short", "<REDACTED>", "true", "${DB_PASSWORD}", "{{ vault }}", "changeme"):
            self.assertFalse(is_secret_value(value), value)

    def test_field_ids_are_stable_names(self):
        text = "a: 1\nPASSWORD: one-secret\nPASSWORD: two-secret\n"
        self.assertEqual({"PASSWORD#1": "one-secret", "PASSWORD#2": "two-secret"}, secret_fields(text, ".env"))
        self.assertEqual({"$.db.password": "s3cret-value"},
                         secret_fields('{"db": {"password": "s3cret-value", "host": "x"}}', ".json"))
        # Source code: only literals are values, never expressions.
        self.assertEqual({"TOKEN#1": "abc12345"}, secret_fields("TOKEN = 'abc12345'\nSECRET = os.environ['X']\n", ".py"))


class RedactorTests(unittest.TestCase):
    def test_text_assignments_and_known_values(self):
        redactor = Redactor({"leaked-value-123"})
        text = "user: digit\npassword: hunter2-long\nurl: http://x?k=leaked-value-123\n"
        self.assertEqual(
            "user: digit\npassword: <REDACTED>\nurl: http://x?k=<REDACTED>\n", redactor.redact(text, ".yml")
        )

    def test_json_is_structural_and_canonical(self):
        out = Redactor(()).redact('{"b": 1, "a": {"api_key": "zzz-123456"}}', ".json")
        self.assertEqual({"a": {"api_key": REDACTED}, "b": 1}, json.loads(out))
        self.assertTrue(out.startswith('{\n  "a"'))

    def test_source_code_expressions_survive(self):
        text = "TOKEN = os.environ['TOKEN']\n"
        self.assertEqual(text, Redactor(()).redact(text, ".py"))

    def test_line_endings_survive(self):
        self.assertEqual("password: <REDACTED>\r\nx: 1\r\n", Redactor(()).redact("password: abcdef12\r\nx: 1\r\n", ""))


class SecretFindingTests(unittest.TestCase):
    def test_classification(self):
        base = {"f": {"A#1": "h1", "B#1": "h1", "C#1": "h1"}}
        live = {"f": {"A#1": "h2", "B#1": "h2", "C#1": "h1"}}
        target = {"f": {"A#1": "h1", "B#1": "h3", "C#1": "h3"}}
        result = compare_secret_fields(base, live, target)
        self.assertEqual(
            [("A#1", "local-only", "warning"), ("B#1", "both-changed", "blocker")],
            [(f["field"], f["change"], f["severity"]) for f in result["findings"]],
        )


class RestoreTests(unittest.TestCase):
    def restore(self, candidate, base, live, target, path="kong/kong.yml"):
        sources = Sources(base=base, live=live, target=target, redactor=Redactor(()))
        return restore(candidate, path, sources), sources.conflicts

    def test_local_change_keeps_the_live_value(self):
        out, conflicts = self.restore(
            "a: 1\npassword: <REDACTED>\n", "a: 0\npassword: default-1\n",
            "a: 0\npassword: rotated-2\n", "a: 1\npassword: default-1\n",
        )
        self.assertEqual(("a: 1\npassword: rotated-2\n", []), (out, conflicts))

    def test_target_only_change_is_taken_not_reverted(self):
        # Live still has the base value, the target changed it: a live-first
        # restore would silently revert the new version's change.
        out, conflicts = self.restore(
            "local: edit\npassword: <REDACTED>\n", "local: x\npassword: old-value-1\n",
            "local: edit\npassword: old-value-1\n", "local: x\npassword: new-value-2\n",
        )
        self.assertEqual(("local: edit\npassword: new-value-2\n", []), (out, conflicts))

    def test_both_changed_keeps_live_and_reports(self):
        out, conflicts = self.restore(
            "x: 1\npassword: <REDACTED>\n", "x: 0\npassword: base-value-1\n",
            "x: 0\npassword: live-value-2\n", "x: 0\npassword: target-value-3\n",
        )
        self.assertEqual("x: 1\npassword: live-value-2\n", out)
        self.assertEqual(1, len(conflicts))

    def test_value_only_in_one_tree(self):
        out, _ = self.restore("token: <REDACTED>\n", None, "token: live-only-1\n", None, "configs/new.yml")
        self.assertEqual("token: live-only-1\n", out)

    def test_multiline_value_restored_from_the_whole_file(self):
        key = "-----BEGIN KEY-----\nabc\ndef\n-----END KEY-----"
        live = f"name: x\n{key}\ntail: 1\n"
        out, _ = self.restore(f"name: x\n{REDACTED}\ntail: 1\n", None, live, None, "configs/key.pem")
        self.assertEqual(live, out)

    def test_repeated_lines_are_told_apart_by_their_neighbours(self):
        live = "[a]\npassword: first-value-1\n[b]\npassword: second-value-2\n"
        candidate = "[a]\npassword: first-value-1\n[b]\npassword: <REDACTED>\nnew: line\n"
        out, _ = self.restore(candidate, None, live, None, "configs/x.ini")
        self.assertEqual("[a]\npassword: first-value-1\n[b]\npassword: second-value-2\nnew: line\n", out)

    def test_ambiguity_is_an_error(self):
        live = "password: one-value-1\npassword: two-value-2\n"
        with self.assertRaises(RestoreError):
            self.restore("x\npassword: <REDACTED>\ny\n", None, live, None, "configs/x.ini")

    def test_json_leaves(self):
        candidate = json.dumps({"db": {"password": REDACTED, "user": "u"}, "n": 2}, indent=2, sort_keys=True) + "\n"
        live = json.dumps({"db": {"password": "live-secret-1", "user": "u"}, "n": 1})
        out, _ = self.restore(candidate, None, live, None, "configs/x.json")
        self.assertEqual({"db": {"password": "live-secret-1", "user": "u"}, "n": 2}, json.loads(out))


class MergeTests(TempDirCase):
    def trees(self, base, live, target):
        result = {}
        for name, files in (("base", base), ("live", live), ("target", target)):
            result[name] = self.tmp / name
            result[name].mkdir()
            for rel, text in files.items():
                write(result[name], rel, text)
        return result

    def test_non_overlapping_changes_merge(self):
        trees = self.trees({"a.yml": "1\n2\n3\n"}, {"a.yml": "one\n2\n3\n", "new.yml": "n\n"}, {"a.yml": "1\n2\nthree\n"})
        result = merge.merge(trees, self.tmp / "repo")
        self.assertEqual([], result.conflicts)
        self.assertEqual("one\n2\nthree\n", (self.tmp / "repo/a.yml").read_text())
        self.assertEqual({("M", "a.yml"), ("A", "new.yml")}, {(c["status"], c["path"]) for c in result.deployment_changes})

    def test_conflict_then_validated_resolution(self):
        trees = self.trees({"a.yml": "x\n", "b.yml": "b\n"}, {"a.yml": "live\n", "b.yml": "b\n"},
                           {"a.yml": "target\n", "b.yml": "b2\n"})
        repo = self.tmp / "repo"
        result = merge.merge(trees, repo)
        self.assertEqual(["a.yml"], result.conflicts)
        self.assertIn("||||||| ", (repo / "a.yml").read_text())  # diff3: base shown
        with self.assertRaisesRegex(NeedsOperator, "unresolved"):
            merge.conclude(repo, result.conflicts, result.stage0)
        (repo / "a.yml").write_text("both\n")
        merge.git(repo, "add", "a.yml")
        (repo / "b.yml").write_text("sneaky\n")
        merge.git(repo, "add", "b.yml")
        with self.assertRaisesRegex(NeedsOperator, "b.yml"):
            merge.conclude(repo, result.conflicts, result.stage0)
        merge.git(repo, "checkout", "MERGE_HEAD", "--", "b.yml")
        changes = merge.conclude(repo, result.conflicts, result.stage0)
        self.assertEqual([{"status": "M", "path": "a.yml"}], changes)

    def test_markers_and_typed_secrets_are_refused(self):
        trees = self.trees({"a.yml": "x\n"}, {"a.yml": "live\n"}, {"a.yml": "target\n"})
        repo = self.tmp / "repo"
        result = merge.merge(trees, repo)
        (repo / "a.yml").write_text("password: typed-in-secret\n")
        merge.git(repo, "add", "a.yml")
        with self.assertRaisesRegex(NeedsOperator, "secret value typed in"):
            merge.conclude(repo, result.conflicts, result.stage0)


class PrepareTests(TempDirCase):
    def test_normalized_hashes_are_reproducible(self):
        raw = {}
        for name, password in (("base", "base-pass-1"), ("live", "live-pass-2"), ("target", "base-pass-1")):
            raw[name] = self.tmp / f"raw-{name}"
            write(raw[name], "configs/app.yml", f"user: x\npassword: {password}\n")
            write(raw[name], ".env", "IGNORED=1\n")
        first = prepare(raw, self.tmp / "one", known_secrets={"tenant-secret-9"})
        second = prepare(raw, self.tmp / "two", known_secrets={"tenant-secret-9"})
        self.assertEqual(first.hashes, second.hashes)
        self.assertFalse((first.normalized["live"] / ".env").exists())
        self.assertIn(REDACTED, (first.normalized["live"] / "configs/app.yml").read_text())
        self.assertEqual(1, first.secrets["warning_count"])
        self.assertEqual([], leaks(self.tmp / "one", first.redactor.values))


class RenderHelperTests(TempDirCase):
    def test_tag_grafting_handles_yaml_tag_forms(self):
        import yaml

        for tags, expected in (
            ("      tags:\n        - always\n", ["always", "render"]),
            ("      tags:\n      - always\n", ["always", "render"]),
            ("      tags: ['always']  # why\n", ["always", "render"]),
            ("      tags: always # why\n", ["always", "render"]),
            ("      tags: ['render']\n", ["render"]),
            ("      tags: # empty\n", ["render"]),
        ):
            with self.subTest(tags=tags):
                playbook = ("- hosts: digit\n  tasks:\n    - name: Copy\n" + tags
                            + "      copy: {src: a, dest: b}\n    - name: Other\n      tags: untouched\n")
                out = render.tag_tasks(playbook, {"Copy"})
                tasks = yaml.safe_load(out)[0]["tasks"]
                self.assertEqual(expected, tasks[0]["tags"])
                self.assertEqual({"src": "a", "dest": "b"}, tasks[0]["copy"])
                self.assertEqual("untouched", tasks[1]["tags"])

    def archive(self, members):
        archive = self.tmp / "test.tar"
        with tarfile.open(archive, "w") as bundle:
            for name, kind, value in members:
                info = tarfile.TarInfo(name)
                info.type = kind
                if kind == tarfile.REGTYPE:
                    data = value.encode()
                    info.size = len(data)
                    bundle.addfile(info, io.BytesIO(data))
                else:
                    info.linkname = value
                    bundle.addfile(info)
        return archive

    def test_archive_links_cannot_escape_on_either_python_path(self):
        cases = (
            [("e", tarfile.SYMTYPE, "d/.."), ("d", tarfile.SYMTYPE, ".")],
            [("d", tarfile.SYMTYPE, "e"), ("e", tarfile.SYMTYPE, "d")],
            [("x", tarfile.LNKTYPE, "a/../../outside"), ("x", tarfile.REGTYPE, "changed")],
            [("d", tarfile.SYMTYPE, "."), ("e", tarfile.SYMTYPE, "d/.."),
             ("e/outside", tarfile.REGTYPE, "changed")],
            [("d", tarfile.SYMTYPE, "."), ("e", tarfile.SYMTYPE, "d"),
             ("d", tarfile.SYMTYPE, ".."), ("e/outside", tarfile.REGTYPE, "changed")],
        )
        for version in ((3, 10), (3, 12)):
            for index, members in enumerate(cases):
                with self.subTest(version=version, case=index):
                    outside = write(self.tmp, "outside", "original")
                    archive = self.archive(members)
                    with mock.patch.object(render.sys, "version_info", version):
                        with self.assertRaises(UpgradeError):
                            render.extract_tar(archive, self.tmp / f"out-{version}-{index}")
                    self.assertEqual("original", outside.read_text())

    def test_unsafe_forward_links_are_skipped_for_git_exports(self):
        archive = self.archive([("e", tarfile.SYMTYPE, "d/.."), ("d", tarfile.SYMTYPE, ".")])
        out = self.tmp / "out"
        render.extract_tar(archive, out, skip_unsafe_links=True)
        self.assertFalse((out / "e").is_symlink())
        self.assertEqual(out, (out / "d").resolve())

    def test_archive_preserves_safe_links_and_duplicate_members(self):
        archive = self.archive([
            ("file", tarfile.REGTYPE, "first"), ("file", tarfile.REGTYPE, "second"),
            ("hard", tarfile.LNKTYPE, "nested/../file"), ("sym", tarfile.SYMTYPE, "file"),
            ("dir", tarfile.SYMTYPE, "."), ("dir/other", tarfile.REGTYPE, "inside"),
        ])
        for version in ((3, 10), (3, 12)):
            out = self.tmp / f"safe-{version}"
            with mock.patch.object(render.sys, "version_info", version):
                render.extract_tar(archive, out)
            self.assertEqual("second", (out / "sym").read_text())
            self.assertEqual((out / "file").stat().st_ino, (out / "hard").stat().st_ino)
            self.assertEqual("inside", (out / "other").read_text())

    def test_forward_hardlink_is_refused_without_extracting_its_target(self):
        archive = self.archive([("hard", tarfile.LNKTYPE, "later"), ("later", tarfile.REGTYPE, "data")])
        with self.assertRaisesRegex(UpgradeError, "already extracted"):
            render.extract_tar(archive, self.tmp / "out")
        self.assertFalse((self.tmp / "out/later").exists())

    def test_tag_grafting_merges_existing_tags(self):
        playbook = (
            "- hosts: digit\n  tasks:\n"
            "    - name: \"Copy one\"\n      copy: {src: a, dest: b}\n"
            "    - name: Copy two\n      tags: ['x']\n      copy: {src: a, dest: b}\n"
            "    - name: Other\n      debug: {msg: hi}\n"
        )
        import yaml

        tasks = yaml.safe_load(render.tag_tasks(playbook, {"Copy one", "Copy two"}))[0]["tasks"]
        self.assertEqual([["render"], ["x", "render"], None], [t.get("tags") for t in tasks])

    def test_grafting_drops_ownership_a_render_cannot_set(self):
        playbook = ("- hosts: digit\n  tasks:\n    - name: Logs\n      file:\n        path: x\n"
                    "        owner: '10001'\n        group: '10001'\n        mode: '0750'\n")
        out = render.tag_tasks(playbook, {"Logs"}, strip_ownership=True)
        self.assertNotIn("owner", out)
        self.assertIn("mode: '0750'", out)

    def test_archive_escapes_are_refused(self):
        archive = self.tmp / "bad.tar"
        with tarfile.open(archive, "w") as bundle:
            info = tarfile.TarInfo("../escape")
            bundle.addfile(info, None)
        with self.assertRaises(UpgradeError):
            render.extract_tar(archive, self.tmp / "out")

    def test_escaping_links_are_skipped_only_when_asked(self):
        archive = self.tmp / "links.tar"
        with tarfile.open(archive, "w") as bundle:
            info = tarfile.TarInfo("node_modules")
            info.type, info.linkname = tarfile.SYMTYPE, "../../elsewhere"
            bundle.addfile(info)
        with self.assertRaises(UpgradeError):
            render.extract_tar(archive, self.tmp / "a")
        render.extract_tar(archive, self.tmp / "b", skip_unsafe_links=True)
        self.assertFalse((self.tmp / "b/node_modules").exists())


class MdmsTests(unittest.TestCase):
    def row(self, value, modified=1):
        return {"tenantid": "pg", "schemacode": "s", "uniqueidentifier": "u", "data": value, "lastmodifiedtime": modified}

    def test_changes_ignore_audit_columns(self):
        before = mdms.index({"eg_mdms_data": [self.row(1)]})
        self.assertEqual([], mdms.changes(before, mdms.index({"eg_mdms_data": [self.row(1, 99)]}))["modified"])
        changed = mdms.changes(before, mdms.index({"eg_mdms_data": [self.row(2)]}))["modified"]
        self.assertEqual(["modify"], [c["kind"] for c in changed])
        self.assertEqual(["delete"], [c["kind"] for c in mdms.changes(before, {"eg_mdms_data": {}})["modified"]])

    def test_resolution_must_cover_every_conflict_exactly(self):
        conflicts = mdms.changes(mdms.index({"eg_mdms_data": [self.row(1)]}),
                                 mdms.index({"eg_mdms_data": [self.row(2)]}))["modified"]
        with self.assertRaises(UpgradeError):
            mdms.resolve(conflicts, {})
        with self.assertRaises(UpgradeError):
            mdms.resolve(conflicts, {"eg_mdms_data:pg|s|u": "maybe"})
        keep = mdms.resolve(conflicts, {"eg_mdms_data:pg|s|u": "backup"})
        self.assertEqual(1, keep[0]["row"]["data"])
        self.assertIn("ON CONFLICT (tenantid, schemacode, uniqueidentifier)", mdms.restore_sql(keep))

    def test_verify_enforces_kept_rows_and_reports_the_rest(self):
        keep = [{"table": "eg_mdms_data", "key": "pg|s|u", "row": self.row(1)}]
        predicted = mdms.index({"eg_mdms_data": [self.row(1)]})
        after = mdms.index({"eg_mdms_data": [self.row(3)]})
        result = mdms.verify(after, predicted, keep)
        self.assertEqual(["eg_mdms_data:pg|s|u"], result["kept_rows_broken"])
        self.assertEqual(1, len(result["unpredicted_modified"]))

    def test_conflict_report_redacts_secret_fields(self):
        conflict = {"table": "t", "key": "k", "kind": "modify",
                    "backup": {"data": {"password": "p-123456"}}, "target": {"data": {"password": "q-123456"}}}
        self.assertNotIn("p-123456", json.dumps(mdms.conflict_report([conflict])))


class FakeDocker(deploy.Docker):
    def __init__(self, inspect, compose_config=None):
        self._inspect, self.compose_config, self.calls = inspect, compose_config, []
        super().__init__(self.fake_run)

    def fake_run(self, args, **_):
        self.calls.append(args)
        if args[:2] == ["docker", "inspect"]:
            return subprocess.CompletedProcess(args, 0, json.dumps([self._inspect[a] for a in args[2:]]), "")
        if "config" in args:
            return subprocess.CompletedProcess(args, 0, json.dumps(self.compose_config), "")
        return subprocess.CompletedProcess(args, 0, "", "")


class DeployPreflightTests(TempDirCase):
    def test_detached_child_keeps_the_checkout_free_of_bytecode(self):
        import shutil

        scripts = self.tmp / "local-setup/scripts"
        shutil.copytree(ROOT / "local-setup/scripts/digit_upgrade", scripts / "digit_upgrade",
                        ignore=shutil.ignore_patterns("__pycache__"))
        shutil.copyfile(ROOT / "local-setup/scripts/deploy_state.py", scripts / "deploy_state.py")
        tenant = write(self.tmp, "local-setup/ansible/inventory/host_vars/t.yml", "tenant: t\n")
        write(self.tmp, ".gitignore", "__pycache__/\nlocal-setup/ansible/inventory/host_vars/t.yml\n")
        run(["git", "init", "-q"], cwd=self.tmp)
        run(["git", "add", "-A"], cwd=self.tmp)
        run(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "fixture"], cwd=self.tmp)
        deployment = deploy.Deployment.__new__(deploy.Deployment)
        deployment.tool_root, deployment.tenant_vars = self.tmp, tenant
        deployment.manifest = {"tenant": "t", "tenant_vars_sha256": deploy.sha256_file(tenant),
                               "target_commit": run(["git", "rev-parse", "HEAD"], cwd=self.tmp).stdout.strip()}
        deployment._check_checkout()
        run_dir = self.tmp / "run"
        run_dir.mkdir()
        argv = ["deploy", str(run_dir), "--confirm", "--base-tenant-vars", str(tenant)]
        args = cli.build_parser().parse_args(argv)
        with mock.patch.object(cli.subprocess, "run") as launch, mock.patch.object(cli, "follow", return_value=0), \
                mock.patch.object(cli.sys, "argv", ["digit-upgrade", *argv]), mock.patch("builtins.print"):
            cli.detach(args)
        command = launch.call_args.args[0]
        child = command[command.index(sys.executable):]
        env = {key: value for key, value in os.environ.items()
               if key not in {"PYTHONDONTWRITEBYTECODE", "PYTHONPYCACHEPREFIX"}}
        env["PYTHONPATH"] = str(scripts)
        # Run the actual generated Python command, stopping at argparse help
        # before any systemd, Docker or deployment operation can run.
        result = subprocess.run([*child, "--help"], env=env, cwd=self.tmp, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        deployment._check_checkout()
        self.assertEqual([], list(scripts.rglob("*.pyc")))

    def test_launcher_does_not_create_checkout_bytecode(self):
        import shutil

        scripts = self.tmp / "scripts"
        shutil.copytree(ROOT / "local-setup/scripts/digit_upgrade", scripts / "digit_upgrade",
                        ignore=shutil.ignore_patterns("__pycache__"))
        for name in ("digit-upgrade", "deploy_state.py"):
            shutil.copyfile(ROOT / "local-setup/scripts" / name, scripts / name)
        result = subprocess.run([sys.executable, str(scripts / "digit-upgrade"), "--help"],
                                capture_output=True, text=True,
                                env={key: value for key, value in os.environ.items() if key != "PYTHONDONTWRITEBYTECODE"})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], list(scripts.rglob("*.pyc")))

    def test_checkout_rejects_untracked_and_ignored_inputs_but_allows_tenant_vars(self):
        repo = self.tmp / "repo"
        repo.mkdir()
        run(["git", "init", "-q"], cwd=repo)
        write(repo, ".gitignore", "*.ignored\nlocal-setup/ansible/inventory/host_vars/t.yml\n")
        run(["git", "add", ".gitignore"], cwd=repo)
        run(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "fixture"], cwd=repo)
        tenant = write(repo, "local-setup/ansible/inventory/host_vars/t.yml", "tenant: t\n")
        deployment = deploy.Deployment.__new__(deploy.Deployment)
        deployment.tool_root, deployment.tenant_vars = repo, tenant
        deployment.manifest = {"tenant": "t", "tenant_vars_sha256": deploy.sha256_file(tenant),
                               "target_commit": run(["git", "rev-parse", "HEAD"], cwd=repo).stdout.strip()}
        write(repo, "notes.txt", "not deployed")
        deployment._check_checkout()
        for rel in ("local-setup/configs/extra.yml", "local-setup/configs/extra.ignored",
                    "local-setup/docker-compose.t.yml", "local-setup/ansible/configs/extra.yml",
                    "local-setup/ansible/files/extra.ignored", "local-setup/kong/new route.yml",
                    "backend/novu-bridge/novu-worker-providers/extra.js"):
            with self.subTest(rel=rel):
                path = write(repo, rel, "unanalysed")
                with self.assertRaisesRegex(UpgradeError, "absent from analysis") as error:
                    deployment._check_checkout()
                self.assertIn(rel, str(error.exception))
                path.unlink()

    def test_missing_image_and_fallback_container_reports_service(self):
        deployment = self.deployment(FakeDocker({}))
        deployment.docker.run = mock.Mock(return_value=subprocess.CompletedProcess([], 1, "", "missing image"))
        deployment.docker.project_containers = mock.Mock(return_value=[])
        stack = self.stack()
        stack.images = {"digit-mcp": {"id": "sha256:gone", "ref": "digit-mcp:local"}}
        with self.assertRaisesRegex(UpgradeError, "digit-mcp:local.*service digit-mcp.*no fallback"):
            deployment._keep_images(stack, "b1")
        self.assertNotIn("keep", stack.images["digit-mcp"])

    def deployment(self, docker):
        run_dir = self.tmp / "run"
        run_dir.mkdir(exist_ok=True)
        (run_dir / "run.json").write_text(json.dumps({"tenant": "t", "status": "READY"}))
        deployment = deploy.Deployment(run_dir, backup_parent=self.tmp / "b", resolution=None, docker=docker,
                                 tool_root=self.tmp)
        deployment.values = {}
        return deployment

    def stack(self, data_directory="/var/lib/postgresql/data"):
        return deploy.StackRecord(digit_dir=str(self.tmp), project="digit", compose_files=[], services=[],
                                  images={}, volumes=[], data_directory=data_directory)

    def postgres(self, mounts):
        return {deploy.POSTGRES: {"Mounts": mounts}}

    def test_data_in_an_anonymous_volume_is_refused(self):
        docker = FakeDocker(self.postgres([{"Type": "volume", "Name": "a" * 64,
                                            "Destination": "/var/lib/postgresql/data"}]))
        with self.assertRaisesRegex(UpgradeError, "not on the named volume"):
            self.deployment(docker)._check_postgres_storage(self.tmp, self.tmp, self.stack())

    def test_new_stack_must_mount_the_same_data(self):
        mounts = [{"Type": "volume", "Name": "digit_postgres_data", "Destination": "/var/lib/postgresql/data"}]
        wrong = {"services": {"postgres-db": {"volumes": [
            {"type": "volume", "source": "postgres_data", "target": "/var/lib/docker-postgresql/data"}]}}}
        write(self.tmp, "local-setup/docker-compose.upgrade-safe.yml", "services: {}\n")
        with self.assertRaisesRegex(UpgradeError, "would not mount postgres_data"):
            self.deployment(FakeDocker(self.postgres(mounts), wrong))._check_postgres_storage(self.tmp, self.tmp, self.stack())
        right = {"services": {"postgres-db": {"volumes": [
            {"type": "volume", "source": "postgres_data", "target": "/var/lib/postgresql/data"}]}}}
        self.deployment(FakeDocker(self.postgres(mounts), right))._check_postgres_storage(self.tmp, self.tmp, self.stack())

    def test_an_interrupted_run_must_be_recovered_first(self):
        first = self.deployment(FakeDocker({}))
        first.dir.mkdir()
        deploy.Journal(first.dir).enter("deploying")
        again = self.deployment(FakeDocker({}))
        with mock.patch.object(deploy, "LOCK_FILE", self.tmp / "lock"):
            with self.assertRaisesRegex(UpgradeError, "digit-upgrade rollback"):
                again.execute()

    def test_recovery_finishes_preflight_interruption_and_allows_retry(self):
        deployment = self.deployment(FakeDocker({}))
        deployment.dir.mkdir()
        deployment.journal = deploy.Journal(deployment.dir)
        deployment.journal.enter("preflight-passed", stack=asdict(self.stack()))
        deployment.cleanup_clone = mock.Mock()
        with mock.patch.object(deploy, "LOCK_FILE", self.tmp / "lock"), \
                mock.patch.object(deploy, "Maintenance") as maintenance:
            deployment.recover()
        maintenance.return_value.off.assert_called_once()
        self.assertEqual("aborted", deploy.Journal(deployment.dir).phase)
        again = self.deployment(FakeDocker({}))
        again._execute = mock.Mock(return_value={"retried": True})
        with mock.patch.object(deploy, "LOCK_FILE", self.tmp / "lock"):
            self.assertEqual({"retried": True}, again.execute())
        again._execute.assert_called_once()

    def test_recovery_keeps_terminal_phases_and_does_not_close_failed_cleanup(self):
        deployment = self.deployment(FakeDocker({}))
        deployment.dir.mkdir()
        deployment.journal = deploy.Journal(deployment.dir)
        deployment.cleanup_clone = mock.Mock()
        for phase in ("deployed", "aborted", "rolled-back", "preflight-passed"):
            with self.subTest(phase=phase):
                deployment.journal.enter(phase, stack=asdict(self.stack()))
                with mock.patch.object(deploy, "LOCK_FILE", self.tmp / "lock"), \
                        mock.patch.object(deploy, "Maintenance") as maintenance:
                    if phase == "preflight-passed":
                        maintenance.return_value.off.side_effect = UpgradeError("firewall cleanup failed")
                        with self.assertRaisesRegex(UpgradeError, "firewall cleanup failed"):
                            deployment.recover()
                    else:
                        deployment.recover()
                self.assertEqual(phase, deploy.Journal(deployment.dir).phase)


class ProcessGroupTests(unittest.TestCase):
    def test_interrupt_stops_the_whole_tree(self):
        process = subprocess.Popen(["bash", "-c", "sleep 300 & echo $!; wait"], stdout=subprocess.PIPE,
                                   text=True, start_new_session=True)
        child = int(process.stdout.readline())
        process.stdout.close()
        deploy.stop_process_group(process, grace=5)
        time.sleep(0.2)
        with self.assertRaises(ProcessLookupError):
            os.kill(child, 0)


class ReviewRegressionTests(TempDirCase):
    """Each test pins a defect found in review."""

    def test_a_failed_command_reports_its_own_output(self):
        with self.assertRaisesRegex(UpgradeError, r"(?s)exit 3.*boom"):
            run(["bash", "-c", "echo boom >&2; exit 3"])
        with self.assertRaisesRegex(UpgradeError, "PASSWORD=<REDACTED>"):
            run(["bash", "-c", "exit 1", "PASSWORD=hunter2-long"])

    def test_json_list_secrets_follow_the_element_not_its_position(self):
        def realm(*clients):
            return json.dumps({"clients": [{"clientId": c, "secret": v} for c, v in clients]}, indent=2, sort_keys=True)
        base = realm(("a", "a-old-secret"))
        live = realm(("a", "a-rotated-secret"))
        target = realm(("new", "new-client-secret"), ("a", "a-old-secret"))
        candidate = Redactor(()).redact(target, ".json")
        sources = Sources(base=base, live=live, target=target, redactor=Redactor(()))
        clients = json.loads(restore(candidate, "identity-keycloak-realm.json", sources))["clients"]
        self.assertEqual({"new": "new-client-secret", "a": "a-rotated-secret"},
                         {c["clientId"]: c["secret"] for c in clients})
        self.assertEqual([], sources.conflicts)

    def test_yaml_restores_by_field_and_keeps_formatting(self):
        base = "# settings\ndb:\n  user: x\n  password: base-secret-1\n"
        live = "# settings\ndb:\n  user: x\n  password: live-secret-2\n"
        target = "# settings\ndb:\n  user: y\n  password: base-secret-1\n"
        candidate = "# settings\ndb:\n  user: y\n  password: <REDACTED>\n"
        out = restore(candidate, "configs/a.yml", Sources(base=base, live=live, target=target, redactor=Redactor(())))
        self.assertEqual("# settings\ndb:\n  user: y\n  password: live-secret-2\n", out)

    def test_block_scalar_secrets_are_redacted_whole_and_restored(self):
        key = "-----BEGIN KEY-----\n    abcdefgh12345678\n    -----END KEY-----"
        live = f"name: x\nprivate_key: |\n    {key}\nafter: 1\n"
        redacted = Redactor(()).redact(live, ".yml")
        self.assertEqual("name: x\nprivate_key: |\n    <REDACTED>\nafter: 1\n", redacted)
        self.assertEqual(["k.yml"], leaks_in(self.tmp, "k.yml", live, "-----BEGIN KEY-----\nabcdefgh12345678\n-----END KEY-----\n"))
        out = restore(redacted, "configs/k.yml", Sources(base=None, live=live, target=None, redactor=Redactor(())))
        self.assertEqual(live, out)

    def test_code_fragments_are_not_secret_values(self):
        for fragment in ("await login();", "SECRET_REVIEW", "get_token(user)"):
            self.assertFalse(is_secret_value(fragment), fragment)

    def test_a_secret_the_target_moved_cannot_be_silently_replaced(self):
        live_root, target_root, overlay = (self.tmp / n for n in ("live", "target", "overlay"))
        write(live_root, "configs/a.yml", "db:\n  password: rotated-on-box\n")
        write(target_root, "configs/a.yml", "services:\n  db:\n    password: target-default\n")
        overlay.mkdir()
        deployment = deploy.Deployment.__new__(deploy.Deployment)
        deployment.manifest = {"secrets": {"findings": [
            {"path": "configs/a.yml", "field": "$.db.password", "change": "both-changed", "severity": "blocker"}]}}
        prepared = mock.Mock(raw={"live": live_root, "target": target_root})
        with self.assertRaisesRegex(UpgradeError, r"configs/a.yml \$\.db\.password"):
            deployment._check_secret_promise(prepared, overlay, [])

    def test_maintenance_rule_is_tagged_and_removed_completely(self):
        calls, present = [], {"n": 0}

        def runner(args, check=True, **_):
            calls.append(args)
            code = 0 if (args[1] == "-C" and present["n"]) else 1 if args[1] == "-C" else 0
            if args[1] == "-I":
                present["n"] += 1
            if args[1] == "-D":
                present["n"] -= 1
            return subprocess.CompletedProcess(args, code, "", "")

        with mock.patch.object(deploy.shutil, "which", side_effect=lambda t: t == "iptables"):
            maintenance = deploy.Maintenance([443, 80, 80], runner)
            maintenance.on()
            maintenance.on()  # idempotent
            maintenance.off()
        self.assertEqual(0, present["n"])
        inserted = next(c for c in calls if c[1] == "-I")
        self.assertIn(deploy.MAINTENANCE_TAG, inserted)
        self.assertIn("80,443", inserted)
        self.assertEqual(["!", "-i", "lo"], inserted[3:6])

    def stack_docker(self, crash_first_start=(), postgres_starting_polls=0):
        """A fake Docker with a three-level depends_on chain and per-container state."""
        config = {"services": {
            "postgres-db": {},
            "egov-mdms-service": {"depends_on": {"postgres-db": {}, "mdms-migration": {}}},
            "egov-user": {"depends_on": {"egov-mdms-service": {"condition": "service_healthy"}}},
        }}
        state = {}
        starts = []
        readiness = {"polls_remaining": postgres_starting_polls}

        def runner(args, check=True, **_):
            out = ""
            if "config" in args:
                out = json.dumps(config)
            elif args[:3] == ["docker", "ps", "-a"]:
                out = args[-1].split("=")[-1]  # the container id is the service name
            elif args[:2] == ["docker", "inspect"]:
                out = json.dumps([{"State": state[args[2]]}])
            elif args[:3] == ["docker", "exec", deploy.POSTGRES] and "pg_isready" in args:
                if readiness["polls_remaining"]:
                    readiness["polls_remaining"] -= 1
                    return subprocess.CompletedProcess(args, 1, "starting up", "")
                state["postgres-db"]["Health"]["Status"] = "healthy"
            elif "up" in args or args[1] in ("start", "restart"):
                names = args[args.index("never") + 1:] if "up" in args else args[2:]
                starts.append((args[1] if args[1] != "compose" else "up", names))
                for name in names:
                    crashed = name in crash_first_start and args[1] != "restart"
                    health = "starting" if name == "postgres-db" and postgres_starting_polls else "healthy"
                    state[name] = {"Running": not crashed, "Health": {"Status": health}}
            return subprocess.CompletedProcess(args, 0, out, "")

        docker = deploy.Docker(runner)
        deployment = deploy.Deployment.__new__(deploy.Deployment)
        deployment.docker, deployment.log = docker, lambda message: None
        stack = deploy.StackRecord(digit_dir=str(self.tmp), project="digit", compose_files=["/c.yml"],
                                   services=["egov-user", "postgres-db", "egov-mdms-service"], images={},
                                   volumes=[], data_directory="/d")
        return deployment, stack, starts

    def test_rollback_starts_in_dependency_waves_and_checks_the_database_first(self):
        deployment, stack, starts = self.stack_docker()
        order = []
        deployment._start_previous(stack, check_database=lambda: order.append(len(starts)))
        self.assertEqual([("up", ["postgres-db"]), ("up", ["egov-mdms-service"]), ("up", ["egov-user"])], starts)
        self.assertEqual([1], order)  # right after PostgreSQL, before any application

    def test_rollback_waits_for_postgres_before_querying_or_starting_applications(self):
        deployment, stack, starts = self.stack_docker(postgres_starting_polls=2)
        checked = []

        def check_database():
            self.assertEqual([("up", ["postgres-db"])], starts)
            health = deployment.docker.inspect("postgres-db")[0]["State"]["Health"]["Status"]
            self.assertEqual("healthy", health, "verification queried PostgreSQL while it was still starting")
            checked.append(True)

        with mock.patch.object(deployment.docker, "run", wraps=deployment.docker.run) as runner, \
                mock.patch.object(deploy.time, "sleep"):
            deployment._start_previous(stack, check_database)
        self.assertEqual([True], checked)
        self.assertEqual(3, sum("pg_isready" in call.args[0] for call in runner.call_args_list))
        self.assertEqual([("up", ["postgres-db"]), ("up", ["egov-mdms-service"]), ("up", ["egov-user"])], starts)

    def test_restart_starts_existing_containers_and_retries_a_lost_race_once(self):
        deployment, stack, starts = self.stack_docker(crash_first_start={"egov-user"})
        deployment.restart_previous(stack)
        self.assertEqual(
            [("start", ["postgres-db"]), ("start", ["egov-mdms-service"]), ("start", ["egov-user"]),
             ("restart", ["egov-user"])],
            starts,
        )


    def test_backup_pins_running_images_and_commits_one_whose_record_is_gone(self):
        calls = []

        def runner(args, check=True, **_):
            calls.append(args)
            code = 1 if args[:2] == ["docker", "tag"] and args[2] == "sha256:gone" else 0
            out = ""
            if args[:3] == ["docker", "ps", "-a"]:
                out = "c-mcp\nc-user"
            elif args[:2] == ["docker", "inspect"]:
                service = {"c-mcp": "digit-mcp", "c-user": "egov-user"}[args[2]]
                out = json.dumps([{"Config": {"Labels": {"com.docker.compose.service": service}}}])
            return subprocess.CompletedProcess(args, code, out, "")

        deployment = deploy.Deployment.__new__(deploy.Deployment)
        deployment.docker, deployment.log = deploy.Docker(runner), lambda message: None
        stack = deploy.StackRecord(digit_dir="/opt/digit", project="digit", compose_files=[], services=[],
                                   images={"egov-user": {"id": "sha256:u", "ref": "egovio/user:1"},
                                           "digit-mcp": {"id": "sha256:gone", "ref": "digit-mcp:local"}},
                                   volumes=[], data_directory="/d")
        deployment._keep_images(stack, "b1")
        self.assertIn(["docker", "tag", "sha256:u", "digit-upgrade-keep/egov-user:b1"], calls)
        self.assertIn(["docker", "commit", "c-mcp", "digit-upgrade-keep/digit-mcp:b1"], calls)
        self.assertEqual("digit-upgrade-keep/digit-mcp:b1", stack.images["digit-mcp"]["keep"])

def leaks_in(root, rel, text, value):
    write(root, rel, text)
    return leaks(root, {value})


class CliTests(unittest.TestCase):
    def test_deploy_needs_explicit_confirmation(self):
        with self.assertRaises(SystemExit), mock.patch("sys.stderr"):
            cli.build_parser().parse_args(["deploy", "/tmp/run"])

    def test_overrides_are_yaml_and_secrets_are_refused(self):
        args = cli.build_parser().parse_args([
            "analyse", "--repo", ".", "--target-ref", "x", "--tenant", "t", "--tenant-vars", "v", "--base-tenant-vars", "v",
            "--backup", "b", "--output", "o", "--base-override", "enable_novu=false",
        ])
        self.assertEqual([("enable_novu", False)], args.base_override)
        with self.assertRaisesRegex(UpgradeError, "cannot set secrets"):
            analyse.analyse(repo=Path("."), target_ref="HEAD", base_ref=None, tenant="t",
                            tenant_vars=ROOT / "local-setup/ansible/inventory/host_vars/_example.yml",
                            base_tenant_vars_file=ROOT / "local-setup/ansible/inventory/host_vars/_example.yml",
                            base_overrides={"db_password": "x"}, backup=Path("."), output=Path("."), excludes=())



class OpenReviewSafetyTests(TempDirCase):
    def test_partial_maintenance_failure_and_interrupt_are_cleaned_up(self):
        for failure in (UpgradeError("v6 unavailable"), deploy.Interrupted("received SIGTERM")):
            with self.subTest(failure=type(failure).__name__):
                present = set()
                def runner(args, check=True, **kwargs):
                    tool, action = args[:2]
                    if action == "-I":
                        if tool == "ip6tables":
                            raise failure
                        present.add(tool)
                    elif action == "-D":
                        present.discard(tool)
                    return subprocess.CompletedProcess(args, 0 if action != "-C" or tool in present else 1, "", "")
                d = deploy.Deployment.__new__(deploy.Deployment)
                d.docker = deploy.Docker(runner)
                d.journal = deploy.Journal(self.tmp)
                d.log = lambda _: None
                d.run_dir = self.tmp
                stack = deploy.StackRecord(str(self.tmp), "digit", [], [], {}, [], "/pgdata")
                d.preflight = mock.Mock(return_value={"stack": stack})
                d.restart_previous = mock.Mock()
                d.cleanup_clone = mock.Mock()
                d.backup = mock.Mock()
                with mock.patch.object(deploy.shutil, "which", return_value=True):
                    with self.assertRaises(type(failure)):
                        d._execute(self.tmp / "deploy.log")
                self.assertFalse(present)
                d.restart_previous.assert_called_once_with(stack)
                d.backup.assert_not_called()
                self.assertEqual("aborted", d.journal.phase)

    def test_failed_recovery_keeps_maintenance_and_reports_instructions(self):
        d = deploy.Deployment.__new__(deploy.Deployment)
        d.docker = mock.Mock()
        d.journal = deploy.Journal(self.tmp)
        d.log = lambda _: None
        d.run_dir = self.tmp
        stack = deploy.StackRecord(str(self.tmp), "digit", [], [], {}, [], "/pgdata")
        d.preflight = mock.Mock(return_value={"stack": stack})
        d.restart_previous = mock.Mock(side_effect=UpgradeError("restart failed"))
        with mock.patch.object(deploy, "Maintenance") as maintenance:
            maintenance.return_value.on.side_effect = UpgradeError("v6 failed")
            with self.assertRaisesRegex(UpgradeError, "digit-upgrade rollback"):
                d._execute(self.tmp / "deploy.log")
            maintenance.return_value.off.assert_not_called()
        self.assertEqual("restart-failed", d.journal.phase)

    def test_missing_container_times_out_without_restart(self):
        d = deploy.Deployment.__new__(deploy.Deployment)
        d._container = mock.Mock(return_value=None)
        d.docker = mock.Mock()
        with mock.patch.object(deploy.time, "monotonic", side_effect=[0, 6]), mock.patch.object(deploy.time, "sleep"):
            with self.assertRaisesRegex(UpgradeError, "container did not appear"):
                d._wait_healthy(mock.Mock(), ["missing"], restart_once=True, seconds=5)
        d.docker.run.assert_not_called()

    def test_each_service_has_its_own_deadline_and_only_one_restart(self):
        d = deploy.Deployment.__new__(deploy.Deployment)
        d._container = lambda _, s: s
        d.docker = mock.Mock()
        d.docker.inspect.return_value = [{"State": {"Running": False}}]
        d.log = lambda _: None
        with mock.patch.object(deploy.time, "monotonic", return_value=0), mock.patch.object(deploy.time, "sleep"):
            with self.assertRaisesRegex(UpgradeError, "after a restart"):
                d._wait_healthy(mock.Mock(), ["broken"], restart_once=True)
        self.assertEqual(1, d.docker.run.call_count)

    def test_other_service_restarts_cannot_extend_a_missing_service_deadline(self):
        d = deploy.Deployment.__new__(deploy.Deployment)
        d._container = lambda _, s: None if s == "missing" else s
        d.docker = mock.Mock()
        d.docker.inspect.return_value = [{"State": {"Running": False}}]
        d.log = lambda _: None
        with mock.patch.object(deploy.time, "monotonic", side_effect=[0, 0, 1, 1, 4, 6]), mock.patch.object(deploy.time, "sleep"):
            with self.assertRaisesRegex(UpgradeError, "missing container did not appear"):
                d._wait_healthy(mock.Mock(), ["missing", "broken"], restart_once=True, seconds=5)

    def test_storage_checks_use_real_order_and_refuse_ordinary_mount_regression(self):
        mounts = [{"Type": "volume", "Name": "digit_postgres_data", "Destination": "/var/lib/postgresql/data"}]
        d = deploy.Deployment.__new__(deploy.Deployment)
        d.tenant, d.values, d.tool_root = "t", {"db_fast_path": False}, self.tmp
        calls = []
        def runner(args, **kwargs):
            calls.append(args)
            if args[1] == "inspect":
                return subprocess.CompletedProcess(args, 0, json.dumps([{"Mounts": mounts}]), "")
            target = "/var/lib/postgresql/data" if any("upgrade-safe" in a for a in args) else "/wrong"
            out = {"services": {"postgres-db": {"volumes": [{"type": "volume", "source": "postgres_data", "target": target}]}}}
            return subprocess.CompletedProcess(args, 0, json.dumps(out), "")
        d.docker = deploy.Docker(runner)
        stack = deploy.StackRecord(str(self.tmp), "digit", [], [], {}, [], "/var/lib/postgresql/data")
        with self.assertRaisesRegex(UpgradeError, "ordinary deployment"):
            d._check_postgres_storage(self.tmp, self.tmp, stack)
        self.assertFalse(any("upgrade-safe" in a for a in calls[-1]))
        write(self.tmp, "local-setup/docker-compose.t.yml", "services: {}")
        normal = deploy.compose_chain("t", {"db_fast_path": True, "data_volume_host_paths": {"postgres_data": "/data"}}, guarded=False, source_root=self.tmp)
        self.assertEqual(["docker-compose.egov-digit.yaml", "docker-compose.fast-path.yml", "docker-compose.hostpaths.yml",
                          "docker-compose.migrations.yml", "docker-compose.monitoring.yml", "docker-compose.matomo.yml",
                          "docker-compose.opensre.yml", "docker-compose.t.yml"], normal)
        guarded = deploy.compose_chain("t", {"db_fast_path": True}, guarded=True, source_root=self.tmp)
        self.assertIn("docker-compose.fast-path.yml", guarded)
        self.assertEqual("docker-compose.upgrade-safe.yml", guarded[-1])

    def test_compose_chain_matches_playbook_for_all_switch_combinations(self):
        import itertools
        import shlex
        import yaml
        from jinja2 import Environment
        play = yaml.safe_load((ROOT / "local-setup/ansible/playbook-deploy.yml").read_text())[0]
        task = next(t for t in play["tasks"] if "compose_files" in t.get("ansible.builtin.set_fact", {}))
        env = Environment()
        env.filters["bool"] = bool
        template = env.from_string(task["ansible.builtin.set_fact"]["compose_files"])
        overlay = self.tmp / "local-setup/docker-compose.t.yml"
        for fast, hostpaths, guarded, tenant_overlay in itertools.product((False, True), repeat=4):
            if tenant_overlay:
                write(self.tmp, "local-setup/docker-compose.t.yml", "services: {}")
            else:
                overlay.unlink(missing_ok=True)
            values = {"db_fast_path": fast, "data_volume_host_paths": {"postgres_data": "/data"} if hostpaths else {}}
            rendered = template.render(**values, upgrade_safe_mode=guarded, inventory_hostname="t",
                                       per_tenant_overlay={"stat": {"exists": tenant_overlay}})
            actual = shlex.split(rendered)[1::2]
            self.assertEqual(actual, deploy.compose_chain("t", values, guarded=guarded, source_root=self.tmp))

    def test_global_git_ignore_does_not_drop_analysed_files(self):
        xdg = self.tmp / "xdg"
        write(xdg, "git/ignore", "*.env\n*.local\nlogs/\n")
        trees = {n: self.tmp / n for n in ("base", "live", "target")}
        for n, tree in trees.items():
            write(tree, "configs/custom.env", n)
            write(tree, "configs/.gitignore", "*.env\n")
        with mock.patch.dict(os.environ, {"XDG_CONFIG_HOME": str(xdg)}):
            result = merge.merge(trees, self.tmp / "workspace")
        self.assertEqual(["configs/custom.env"], result.conflicts)
        self.assertEqual([{"status": "M", "path": "configs/custom.env"}], result.local_changes)


class ExplicitInputsTests(TempDirCase):
    def setUp(self):
        super().setUp()
        self.base_vars = write(self.tmp, "base.yml", "feature: old\npassword: base-private-secret\n")
        self.target_vars = write(self.tmp, "target.yml", "feature: new\npassword: target-private-secret\n")
        self.live = self.tmp / "live"
        write(self.live, "configs/app.yml", "feature: old\n")
        self.output = self.tmp / "runs"

    def renderer(self, source, tenant, vars_file, destination, **kwargs):
        values = analyse.load_yaml(vars_file)
        write(destination, "configs/app.yml", f"feature: {values['feature']}\n")
        return render.OWN

    def patches(self):
        import contextlib
        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(render, "resolve_commit", side_effect=lambda _, ref: ref))
        stack.enter_context(mock.patch.object(render, "export_commit"))
        stack.enter_context(mock.patch.object(render, "preflight"))
        stack.enter_context(mock.patch.object(render, "render", side_effect=self.renderer))
        return stack

    def analyse(self):
        with self.patches():
            return analyse.analyse(repo=self.tmp, target_ref="target", base_ref="base", tenant="t",
                                   tenant_vars=self.target_vars, base_tenant_vars_file=self.base_vars,
                                   base_overrides={}, backup=self.live, output=self.output, excludes=())

    def test_old_and_target_settings_are_separate_and_private(self):
        run_dir = self.analyse()
        manifest = analyse.read_json(run_dir / "run.json")
        self.assertEqual([], manifest["local_changes"])
        self.assertEqual("feature: new\n", (run_dir / "candidate/configs/app.yml").read_text())
        self.assertEqual([], leaks(run_dir, ("base-private-secret", "target-private-secret")))
        d = deploy.Deployment(run_dir, backup_parent=self.tmp / "backup", resolution=None,
                              tool_root=self.tmp, base_tenant_vars_file=self.base_vars)
        self.base_vars.write_text("feature: changed\n")
        with mock.patch.object(deploy.os, "geteuid", return_value=0), mock.patch.object(deploy.shutil, "which", return_value=True):
            with self.assertRaisesRegex(UpgradeError, "base tenant variables changed"):
                d.preflight(self.tmp / "scratch")

    def test_secrets_from_both_settings_files_are_redacted_in_rendered_outputs(self):
        write(self.live, "configs/app.yml", "feature: old\npassword: base-private-secret\n")
        def renderer(source, tenant, vars_file, destination, **kwargs):
            values = analyse.load_yaml(vars_file)
            write(destination, "configs/app.yml", f"feature: {values['feature']}\npassword: {values['password']}\n")
            return render.OWN
        with self.patches(), mock.patch.object(render, "render", side_effect=renderer):
            run_dir = analyse.analyse(repo=self.tmp, target_ref="target", base_ref="base", tenant="t",
                                      tenant_vars=self.target_vars, base_tenant_vars_file=self.base_vars,
                                      base_overrides={}, backup=self.live, output=self.output, excludes=())
        self.assertIn("password: <REDACTED>", (run_dir / "candidate/configs/app.yml").read_text())
        self.assertEqual([], leaks(run_dir, ("base-private-secret", "target-private-secret")))

    def test_modified_saved_inputs_cannot_be_used_for_unmanaged_decisions(self):
        write(self.live, "configs/extra.yml", "extra: yes\n")
        with self.assertRaises(NeedsOperator):
            self.analyse()
        run_dir = next(self.output.glob("digit-upgrade-*"))
        (run_dir / "inputs/live/configs/extra.yml").write_text("tampered\n")
        choices = write(self.tmp, "choices.json", '{"configs/extra.yml":"adopt"}')
        with self.assertRaisesRegex(UpgradeError, "saved normalized inputs changed"):
            analyse.resume(run_dir, acknowledge_secret_review=False, unmanaged_resolution=choices)

    def test_unmanaged_files_require_exact_decisions_and_leave_is_not_adopted(self):
        write(self.live, "configs/obsolete.yml", "old: yes\npassword: obsolete-private-secret\n")
        with self.assertRaises(NeedsOperator):
            self.analyse()
        run_dir = next(self.output.glob("digit-upgrade-*"))
        manifest = analyse.read_json(run_dir / "run.json")
        self.assertEqual("UNMANAGED", manifest["status"])
        self.assertFalse((run_dir / "candidate").exists())
        self.assertEqual([], leaks(run_dir, ("obsolete-private-secret",)))
        choices = write(self.tmp, "choices.json", '{}')
        with self.assertRaisesRegex(UpgradeError, "cover every reported path exactly"):
            analyse.resume(run_dir, acknowledge_secret_review=False, unmanaged_resolution=choices)
        choices.write_text('{"configs/obsolete.yml":"leave"}')
        analyse.resume(run_dir, acknowledge_secret_review=False, unmanaged_resolution=choices)
        manifest = analyse.read_json(run_dir / "run.json")
        self.assertEqual("READY", manifest["status"])
        self.assertEqual([], manifest["deployment_changes"])
        self.assertNotIn("obsolete.yml", (run_dir / "local-changes.patch").read_text())
        self.assertFalse((run_dir / "candidate/configs/obsolete.yml").exists())
        self.assertTrue((self.live / "configs/obsolete.yml").exists())
        self.assertIn("may remain on disk", (run_dir / "report.md").read_text())
        with self.assertRaisesRegex(UpgradeError, "already fixed"):
            analyse.resume(run_dir, acknowledge_secret_review=False, unmanaged_resolution=choices)

    def test_adopt_and_leave_when_target_adds_the_same_path(self):
        for choice in ("adopt", "leave"):
            with self.subTest(choice=choice):
                self.output = self.tmp / choice
                write(self.live, "configs/new.yml", "value: operator\n")
                def renderer(source, tenant, vars_file, destination, **kwargs):
                    self.renderer(source, tenant, vars_file, destination, **kwargs)
                    if source.name == "target-source":
                        write(destination, "configs/new.yml", "value: release\n")
                    return render.OWN
                with self.patches(), mock.patch.object(render, "render", side_effect=renderer):
                    with self.assertRaises(NeedsOperator):
                        analyse.analyse(repo=self.tmp, target_ref="target", base_ref="base", tenant="t",
                                        tenant_vars=self.target_vars, base_tenant_vars_file=self.base_vars,
                                        base_overrides={}, backup=self.live, output=self.output, excludes=())
                run_dir = next(self.output.glob("digit-upgrade-*"))
                choices = write(self.tmp, "choices.json", '{"configs/new.yml":"' + choice + '"}')
                if choice == "adopt":
                    with self.assertRaises(NeedsOperator):
                        analyse.resume(run_dir, acknowledge_secret_review=False, unmanaged_resolution=choices)
                    self.assertEqual("CONFLICTS", analyse.read_json(run_dir / "run.json")["status"])
                else:
                    analyse.resume(run_dir, acknowledge_secret_review=False, unmanaged_resolution=choices)
                    self.assertEqual("value: release\n", (run_dir / "candidate/configs/new.yml").read_text())

    def test_existing_adopted_additions_are_not_unmanaged(self):
        write(self.live, "configs/custom.yml", "custom: yes\n")
        write(self.live, ".digit-deploy-state/overrides.json", '{"configs/custom.yml":{"rendered":null,"carried":"hash"}}')
        run_dir = self.analyse()
        self.assertEqual([], analyse.read_json(run_dir / "run.json")["unmanaged"])
        self.assertTrue((run_dir / "candidate/configs/custom.yml").is_file())

    def test_old_runs_require_fresh_analysis(self):
        run_dir = self.tmp / "old-run"
        run_dir.mkdir()
        write(run_dir, "run.json", '{"status":"READY"}')
        with self.assertRaisesRegex(UpgradeError, "re-analyse"):
            analyse.resume(run_dir, acknowledge_secret_review=False)


class NewReviewSecretTests(TempDirCase):
    def prepared(self, live_secret, target_secret, *, target_text=None):
        raw = {name: self.tmp / name for name in ("base", "live", "target")}
        write(raw["base"], "configs/auth.yml", "password: original-secret-123\n")
        write(raw["live"], "configs/auth.yml", f"password: {live_secret}\n")
        write(raw["target"], "configs/auth.yml", target_text or f"password: {target_secret}\n")
        prepared = prepare(raw, self.tmp / "normalized", known_secrets=())
        d = deploy.Deployment.__new__(deploy.Deployment)
        d.dir, d.run_dir = self.tmp / "deploy", self.tmp / "run"
        d.run_dir.mkdir()
        merge_result = merge.merge(prepared.normalized, d.run_dir / "workspace")
        self.assertEqual([], merge_result.deployment_changes)
        merge.export_worktree(d.run_dir / "workspace", d.run_dir / "candidate")
        d.manifest = {"deployment_changes": [], "secrets": prepared.secrets}
        return d, prepared

    def test_local_password_only_change_is_carried_and_becomes_an_override(self):
        import deploy_state
        d, prepared = self.prepared("rotated-live-secret-456", "original-secret-123")
        self.assertEqual("local-only", prepared.secrets["findings"][0]["change"])
        overlay, deleted, conflicts = d._materialize(prepared, self.tmp)
        self.assertEqual([], conflicts)
        self.assertEqual("password: rotated-live-secret-456\n", (overlay / "configs/auth.yml").read_text())
        d._check_secret_promise(prepared, overlay, deleted)
        deployed = self.tmp / "deployed"
        write(deployed, "configs/auth.yml", "password: original-secret-123\n")
        deploy_state.adopt(str(deployed), str(overlay), deleted)
        deploy_state.record(str(deployed), "target")
        deploy_state.begin(str(deployed))
        write(deployed, "configs/auth.yml", "password: original-secret-123\n")
        self.assertEqual(0, deploy_state.reapply(str(deployed))[0])
        self.assertIn("rotated-live-secret-456", (deployed / "configs/auth.yml").read_text())
        self.assertEqual([], leaks(d.run_dir, ("original-secret-123", "rotated-live-secret-456")))

    def test_both_changed_password_can_keep_live_after_review(self):
        d, prepared = self.prepared("rotated-live-secret-456", "new-target-secret-789")
        self.assertEqual("both-changed", prepared.secrets["findings"][0]["change"])
        overlay, deleted, conflicts = d._materialize(prepared, self.tmp)
        self.assertTrue(conflicts)  # preflight still requires acknowledgement
        d._check_secret_promise(prepared, overlay, deleted)
        self.assertIn("rotated-live-secret-456", (overlay / "configs/auth.yml").read_text())
        self.assertEqual([], leaks(d.run_dir, ("new-target-secret-789", "rotated-live-secret-456")))

    def test_secret_paths_respect_deletions_and_unmanaged_leave(self):
        findings = [{"path": "configs/auth.yml", "change": "local-only"}]
        self.assertEqual([{"path": "configs/auth.yml", "status": "M"}], analyse.include_secret_changes([], findings))
        deleted = [{"path": "configs/auth.yml", "status": "D"}]
        self.assertEqual(deleted, analyse.include_secret_changes(deleted, findings))
        self.assertEqual([], analyse.include_secret_changes([], []))
        self.assertIsNone(analyse.include_secret_changes(None, findings))

    def test_missing_local_secret_is_refused_even_when_only_a_warning(self):
        raw = {name: self.tmp / name for name in ("live", "target")}
        write(raw["live"], "configs/auth.yml", "password: live-rotated-secret\n")
        write(raw["target"], "configs/auth.yml", "feature: new\n")
        d = deploy.Deployment.__new__(deploy.Deployment)
        d.manifest = {"secrets": {"findings": [{"path": "configs/auth.yml", "field": "$.password",
                        "severity": "warning", "change": "local-only"}]}}
        overlay = self.tmp / "overlay"
        overlay.mkdir()
        with self.assertRaisesRegex(UpgradeError, "cannot keep the box's value"):
            d._check_secret_promise(mock.Mock(raw=raw), overlay, [])

    def test_empty_auto_base_candidates_give_an_operator_error(self):
        with mock.patch.object(render, "base_candidates", return_value=[]):
            with self.assertRaisesRegex(UpgradeError, "--base-ref"):
                analyse._find_base(self.tmp, self.tmp, "target", "t", self.tmp / "vars", self.tmp, ())


class VolumeStorageTests(TempDirCase):
    def setUp(self):
        super().setUp()
        self.root = self.tmp / "docker"
        self.mountpoint = self.root / "volumes/test-volume/_data"
        self.mountpoint.mkdir(parents=True)
        self.device = self.tmp / "real-data"
        self.device.mkdir()
        self.info = {"Name": "test-volume", "Driver": "local", "Options": None, "Mountpoint": str(self.mountpoint)}
        self.calls = []
        def runner(args, **kwargs):
            self.calls.append(args)
            out = json.dumps([self.info]) if args[1:3] == ["volume", "inspect"] else str(self.root)
            return subprocess.CompletedProcess(args, 0, out, "")
        self.d = deploy.Deployment.__new__(deploy.Deployment)
        self.d.docker = deploy.Docker(runner)
        self.d.backup_parent = self.tmp / "backups"
        self.stack = deploy.StackRecord(str(self.tmp / "digit"), "project", [], [], {}, ["test-volume"], "/pgdata")

    def bind(self):
        self.info["Options"] = {"type": "none", "o": "bind", "device": str(self.device)}

    def test_bind_uses_device_and_ordinary_volume_uses_mountpoint(self):
        self.assertEqual(str(self.mountpoint), self.d._volume_storage("test-volume")["path"])
        self.bind()
        self.assertEqual(str(self.device), self.d._volume_storage("test-volume")["path"])

    def test_legacy_bind_backup_is_rejected_before_stopping_anything(self):
        self.bind()
        with self.assertRaisesRegex(UpgradeError, "legacy backup.*may be empty"):
            self.d._rollback(self.tmp / "old-backup", self.stack)
        self.assertTrue(all(args[1] in ("volume", "info") for args in self.calls))
        self.assertTrue(self.device.is_dir())

    def test_legacy_ordinary_backup_remains_supported(self):
        self.d._validate_volume_storage(self.stack, restore=True)
        self.assertEqual("volume", self.stack.volume_storage["test-volume"]["kind"])

    def test_malformed_new_metadata_is_not_treated_as_a_legacy_backup(self):
        self.stack.volume_storage = {"test-volume": None}
        with self.assertRaisesRegex(UpgradeError, "metadata.*malformed"):
            self.d._rollback(self.tmp / "backup", self.stack)

    def test_changed_device_is_rejected_before_restore(self):
        self.bind()
        self.stack.volume_storage = {"test-volume": self.d._volume_storage("test-volume")}
        other = self.tmp / "other-data"
        other.mkdir()
        self.info["Options"] = {**self.info["Options"], "device": str(other)}
        with self.assertRaisesRegex(UpgradeError, "changed since"):
            self.d._rollback(self.tmp / "backup", self.stack)
        self.assertTrue(self.device.is_dir())

    def test_unsupported_and_unsafe_storage_are_refused(self):
        for options in ({"type": "nfs", "o": "addr=host", "device": ":/data"},
                        {"type": "none", "o": "bind,ro", "device": str(self.device)},
                        {"type": "none", "o": "bind", "device": "/"},
                        {"type": "none", "o": "bind", "device": "relative/path"}):
            with self.subTest(options=options):
                self.info["Options"] = options
                with self.assertRaises(UpgradeError):
                    self.d._volume_storage("test-volume")
        self.info["Driver"] = "unsupported-driver"
        with self.assertRaisesRegex(UpgradeError, "local Docker volume"):
            self.d._volume_storage("test-volume")

    def test_space_and_backup_use_the_saved_data_path(self):
        self.bind()
        self.stack.volume_storage = {"test-volume": self.d._volume_storage("test-volume")}
        self.d.log = lambda _: None
        self.d.journal = mock.Mock()
        self.d.backup_parent.mkdir()
        digit = Path(self.stack.digit_dir)
        digit.mkdir()
        with mock.patch.object(deploy, "run", return_value=subprocess.CompletedProcess([], 0, "10 bytes", "")) as runner:
            self.d._check_space(digit, self.stack)
            self.assertIn(["du", "-sb", str(self.device)], [c.args[0] for c in runner.call_args_list])
        self.d._keep_images = mock.Mock()
        self.d.docker.inspect = mock.Mock(return_value=[{"Id": "postgres-id"}])
        self.d.docker.project_containers = mock.Mock(return_value=[])
        self.d.docker.snapshot = mock.Mock(return_value={})
        with mock.patch.object(deploy, "run_streaming"), mock.patch.object(self.d, "_archive_directory") as archive:
            backup = self.d.backup(self.stack)
        self.assertIn(mock.call(self.device, backup / "volumes/test-volume.tar.zst"), archive.call_args_list)
        self.assertEqual(str(self.device), json.loads((backup / "stack.json").read_text())["volume_storage"]["test-volume"]["path"])

if __name__ == "__main__":
    unittest.main()
