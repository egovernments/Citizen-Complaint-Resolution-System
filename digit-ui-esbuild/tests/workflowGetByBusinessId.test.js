// The employee inbox reads complaint history through pgr-services' _chronology by passing { url } as
// the fifth argument of Digit.WorkflowService.getByBusinessId (#2846). These tests pin both halves:
// the shared WorkflowService honours that argument, and the inbox passes the chronology URL.
// Run from digit-ui-esbuild/:  node --test tests/workflowGetByBusinessId.test.js
//
// WorkFlow.js is ESM with an HTTP client import, so it is bundled to CJS with the repo's own esbuild and
// its Request helper is replaced by a recorder — no network.

const { test, before } = require("node:test");
const assert = require("node:assert/strict");
const path = require("path");
const fs = require("fs");
const os = require("os");
const esbuild = require("esbuild");

const ENTRY = path.join(__dirname, "../packages/libraries/src/services/elements/WorkFlow.js");
const INBOX = path.join(__dirname, "../products/pgr/src/hooks/pgr/usePGRInboxSearch.js");
const OUT = path.join(os.tmpdir(), `workflowGetByBusinessId.cjs.${process.pid}.js`);
const RAW = "/egov-workflow-v2/egov-wf/process/_search";
const CHRONOLOGY = "/pgr-services/v2/request/_chronology";

const recordRequests = {
  name: "record-requests",
  setup(build) {
    build.onResolve({ filter: /atoms\/Utils\/Request$/ }, () => ({ path: "request-recorder", namespace: "stub" }));
    build.onLoad({ filter: /.*/, namespace: "stub" }, () => ({
      contents: "export const Request = (options) => { globalThis.__requests.push(options); return Promise.resolve({ ProcessInstances: [] }); };",
      loader: "js",
    }));
  },
};

let WorkflowService;
before(async () => {
  await esbuild.build({ entryPoints: [ENTRY], bundle: true, format: "cjs", platform: "node", outfile: OUT, plugins: [recordRequests], logLevel: "silent" });
  global.window = { globalConfigs: { getConfig: () => undefined } }; // urls.js reads it at import time
  global.Digit = { UserService: { getUser: () => null } };
  ({ WorkflowService } = require(OUT));
});
process.on("exit", () => {
  try {
    fs.unlinkSync(OUT);
  } catch (e) {
    /* already gone */
  }
});

const lastRequest = async (call) => {
  globalThis.__requests = [];
  await call();
  assert.equal(globalThis.__requests.length, 1);
  return globalThis.__requests[0];
};

test("getByBusinessId sends the request to the url passed as its fifth argument", async () => {
  const req = await lastRequest(() => WorkflowService.getByBusinessId("bo", "PG-1,PG-2", {}, false, { url: CHRONOLOGY }));
  assert.equal(req.url, CHRONOLOGY);
  assert.deepEqual(req.params, { tenantId: "bo", businessIds: "PG-1,PG-2", history: false });
});

test("without the fifth argument getByBusinessId keeps the raw workflow search (other modules)", async () => {
  const req = await lastRequest(() => WorkflowService.getByBusinessId("bo", "PG-1"));
  assert.equal(req.url, RAW);
});

test("the employee inbox passes the chronology url to getByBusinessId", () => {
  const src = fs.readFileSync(INBOX, "utf8");
  const call = src.match(/Digit\.WorkflowService\.getByBusinessId\(([\s\S]*?)\);/);
  assert.ok(call, "the inbox no longer calls Digit.WorkflowService.getByBusinessId — update this test");
  assert.match(call[1], /\{\s*url:\s*"\/pgr-services\/v2\/request\/_chronology"\s*\}/);
});
