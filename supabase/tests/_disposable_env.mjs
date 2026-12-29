/**
 * Shared fail-safe disposable environment loader for Uplift integration tests.
 *
 * Requires an explicit disposable `uplift-test` target; NEVER defaults to or
 * permits implicit execution against persistent `uplift-local`.
 *
 * Required environment variables:
 *   UPLIFT_SUPABASE_PROJECT_ID=uplift-test
 *   UPLIFT_SUPABASE_WORKDIR=<path to temporary disposable Supabase workdir>
 */

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";

const EXPECTED_PROJECT_ID = "uplift-test";

function failConfig(reason) {
  console.error(
    [
      `REFUSED TO RUN: ${reason}`,
      "",
      "Integration suites mutate immutable database tables (public.alarms / public.device_revocation_events)",
      "and MUST run ONLY against an explicit disposable `uplift-test` Supabase stack.",
      "",
      "Required environment variables:",
      `  UPLIFT_SUPABASE_PROJECT_ID=${EXPECTED_PROJECT_ID}`,
      "  UPLIFT_SUPABASE_WORKDIR=<absolute path to temp workdir containing supabase/config.toml>",
      "",
      "Persistent `uplift-local` is never targeted implicitly.",
    ].join("\n"),
  );
  process.exit(1);
}

function parseConfigToml(configPath) {
  const content = fs.readFileSync(configPath, "utf8");
  const projectMatch = content.match(/^\s*project_id\s*=\s*"([^"]+)"\s*$/m);
  if (!projectMatch) {
    failConfig(`Could not parse project_id from ${configPath}.`);
  }
  const lines = content.split(/\r?\n/);
  let inApiSection = false;
  let apiPort = null;
  for (const line of lines) {
    const sectionMatch = line.match(/^\s*\[([^\]]+)\]\s*$/);
    if (sectionMatch) {
      inApiSection = sectionMatch[1].trim() === "api";
      continue;
    }
    if (inApiSection) {
      const portMatch = line.match(/^\s*port\s*=\s*(\d+)\s*$/);
      if (portMatch) {
        apiPort = Number(portMatch[1]);
        break;
      }
    }
  }
  if (!Number.isInteger(apiPort) || apiPort <= 0) {
    failConfig(`Could not parse [api].port from ${configPath}.`);
  }
  return {
    projectId: projectMatch[1].trim(),
    apiPort,
  };
}

function isLoopbackHost(hostname) {
  const lower = hostname.toLowerCase();
  return lower === "127.0.0.1" || lower === "localhost" || lower === "::1" || lower === "[::1]";
}

export function loadDisposableEnv({ includeDockerEdgeEnv = false } = {}) {
  const projectId = process.env.UPLIFT_SUPABASE_PROJECT_ID?.trim();
  if (!projectId) {
    failConfig("UPLIFT_SUPABASE_PROJECT_ID is not set.");
  }
  if (projectId !== EXPECTED_PROJECT_ID) {
    failConfig(
      `UPLIFT_SUPABASE_PROJECT_ID must be "${EXPECTED_PROJECT_ID}", got "${projectId}".`,
    );
  }

  const rawWorkdir = process.env.UPLIFT_SUPABASE_WORKDIR?.trim();
  if (!rawWorkdir) {
    failConfig("UPLIFT_SUPABASE_WORKDIR is not set.");
  }
  const workdir = path.resolve(rawWorkdir);
  const cwd = path.resolve(process.cwd());
  if (workdir.toLowerCase() === cwd.toLowerCase()) {
    failConfig("UPLIFT_SUPABASE_WORKDIR must not point to the repository working directory.");
  }

  const configPath = path.join(workdir, "supabase", "config.toml");
  if (!fs.existsSync(configPath)) {
    failConfig(`Disposable config not found at ${configPath}.`);
  }

  const { projectId: configProjectId, apiPort: configApiPort } = parseConfigToml(configPath);
  if (configProjectId !== EXPECTED_PROJECT_ID) {
    failConfig(
      `${configPath} declares project_id="${configProjectId}", expected "${EXPECTED_PROJECT_ID}".`,
    );
  }

  const dbContainer = `supabase_db_${EXPECTED_PROJECT_ID}`;
  const edgeContainer = `supabase_edge_runtime_${EXPECTED_PROJECT_ID}`;

  const supaArgs = ["--yes", "supabase@3.7.0", "status", "-o", "env", "--workdir", workdir];
  const supaRes = spawnSync(
    process.platform === "win32" ? "cmd.exe" : "npx",
    process.platform === "win32" ? ["/c", "npx", ...supaArgs] : supaArgs,
    { encoding: "utf8" },
  );
  if (supaRes.status !== 0) {
    failConfig(
      `supabase status failed for disposable workdir ${workdir} (exit=${supaRes.status}): ${(supaRes.stderr || supaRes.stdout || "").trim()}`,
    );
  }

  const env = {};
  for (const line of (supaRes.stdout || "").split(/\r?\n/)) {
    const m = line.match(/^([A-Z0-9_]+)="?(.*?)"?$/);
    if (m) env[m[1]] = m[2];
  }

  if (includeDockerEdgeEnv) {
    const edgeOut = spawnSync("docker", ["exec", edgeContainer, "printenv"], { encoding: "utf8" });
    if (edgeOut.status !== 0) {
      failConfig(`Could not inspect running container ${edgeContainer} (exit=${edgeOut.status}).`);
    }
    for (const line of (edgeOut.stdout || "").split(/\r?\n/)) {
      const idx = line.indexOf("=");
      if (idx > 0) {
        const k = line.slice(0, idx);
        if (!env[k]) env[k] = line.slice(idx + 1);
      }
    }
  }

  const url = env.API_URL;
  if (!url) {
    failConfig("API_URL missing from disposable supabase status output.");
  }
  let parsedUrl;
  try {
    parsedUrl = new URL(url);
  } catch {
    failConfig(`API_URL is not a valid URL: "${url}".`);
  }
  if (parsedUrl.protocol !== "http:" || !isLoopbackHost(parsedUrl.hostname)) {
    failConfig(`API_URL must be an HTTP loopback address, got "${url}".`);
  }
  const actualPort = parsedUrl.port ? Number(parsedUrl.port) : 80;
  if (actualPort !== configApiPort) {
    failConfig(
      `API_URL port (${actualPort}) does not match [api].port (${configApiPort}) in ${configPath}.`,
    );
  }

  const anonKey = env.ANON_KEY || env.PUBLISHABLE_KEY || env.SUPABASE_ANON_KEY;
  const serviceKey = env.SERVICE_ROLE_KEY || env.SECRET_KEY || env.SUPABASE_SERVICE_ROLE_KEY;
  if (!anonKey) failConfig("Missing ANON_KEY/PUBLISHABLE_KEY from disposable supabase status.");
  if (!serviceKey) failConfig("Missing SERVICE_ROLE_KEY/SECRET_KEY from disposable supabase status.");

  const mailpitUrl = env.MAILPIT_URL || env.INBUCKET_URL || "";
  const jwtSecret = env.SUPABASE_INTERNAL_JWT_SECRET || env.JWT_SECRET || "";

  return {
    projectId: EXPECTED_PROJECT_ID,
    workdir,
    dbContainer,
    edgeContainer,
    url,
    mailpitUrl,
    anonKey,
    serviceKey,
    jwtSecret,
  };
}
