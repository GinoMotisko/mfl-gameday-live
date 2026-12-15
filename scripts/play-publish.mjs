#!/usr/bin/env node
/**
 * scripts/play-publish.mjs
 *
 * Zero-Browser, Zero-Third-Party-Dependency Google Play Publisher & Vitals CLI
 * for GameDay Live (`com.motiskoventures.gameday`, Account `7669036577809025288`).
 *
 * Security & Operational Architecture:
 * 1. Zero npm supply-chain surface: uses built-in Node 22+ `node:crypto` RS256 JWT + `fetch`
 *    directly against Google's official `androidpublisher v3` & `playdeveloperreporting v1beta1` APIs.
 * 2. Least-privilege 1Password vault isolation: decrypts local Windows DPAPI token
 *    (`keystore/gameday-op-sa.dpapi`, scoped strictly to `GameDay:read_items`), pipes the
 *    GCP Service Account JSON into RAM via `op document get`, mints an ephemeral OAuth2 token,
 *    and writes ZERO secrets to disk, env vars, or argv.
 * 3. Initial Review Queue Lockout: blocks any mutating Play API commit while initial Play Store
 *    review is pending (`play.google.com` HTTP 404) unless `--override-initial-review-lock` is passed.
 * 4. Cryptographic `.aab` & `24-bit RGB` PNG Pre-Flight Gates: verifies signing certificate SHA-256,
 *    embedded R8 `proguard.map`, and PNG `IHDR` `colorType === 2` (Truecolor RGB, no alpha) locally,
 *    and runs server-side `edits.validate` before `edits.commit`.
 *
 * Usage:
 *   node scripts/play-publish.mjs status
 *   node scripts/play-publish.mjs telemetry [--days=30] [--ga-property=<ID>]
 *   node scripts/play-publish.mjs vitals
 *   node scripts/play-publish.mjs reviews
 *   node scripts/play-publish.mjs validate-bundle --aab=app/build/outputs/bundle/playStoreRelease/app-playStore-release.aab
 *   node scripts/play-publish.mjs upload-internal --aab=<path> --notes="Release notes" [--dry-run]
 *   node scripts/play-publish.mjs promote --from=internal --to=production [--rollout=0.20] [--notes="..."] [--dry-run]
 *   node scripts/play-publish.mjs halt-release --track=production --version-code=7
 *   node scripts/play-publish.mjs sync-listing --title="..." --short="..." --full-file=<path> [--dry-run]
 *   node scripts/play-publish.mjs sync-graphics --dir=<2-App-Bundle-And-Store-Graphics> [--dry-run]
 */

import { execFileSync, execSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..');

export const PACKAGE_NAME = 'com.motiskoventures.gameday';
export const DIRECT_PACKAGE_NAME = 'com.mflgameday.live';
export const FIREBASE_PROJECT_ID = 'motisko-gameday-play-api';
export const FIREBASE_PROJECT_NUMBER = '891183575554';
export const DEFAULT_GA4_PROPERTY_ID = '569551036';
export const FIREBASE_APP_IDS = {
  playStore: '1:891183575554:android:2475aef73144c43bd9ed1b',
  direct: '1:891183575554:android:fefec3677c9436b6d9ed1b'
};
export const EXPECTED_CERT_SHA256 = '4FFDDDA61399A4B04CF9A530AD68727F702D6DBBF6754107500265A7E2E350EB';
export const OP_VAULT_NAME = 'GameDay';
export const OP_DOCUMENT_TITLE = 'Google Play Publisher Service Account';
export const DEFAULT_DPAPI_PATH = path.join(REPO_ROOT, 'keystore', 'gameday-op-sa.dpapi');

const ANDROID_PUBLISHER_BASE = `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${PACKAGE_NAME}`;
const ANDROID_PUBLISHER_UPLOAD = `https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications/${PACKAGE_NAME}`;
const REPORTING_BASE = `https://playdeveloperreporting.googleapis.com/v1beta1/apps/${PACKAGE_NAME}`;
const PUBLIC_STORE_URL = `https://play.google.com/store/apps/details?id=${PACKAGE_NAME}`;

export function parseArgs(argv) {
  const positional = [];
  const flags = {};
  for (const arg of argv) {
    if (arg.startsWith('--')) {
      const eq = arg.indexOf('=');
      if (eq > 0) {
        flags[arg.slice(2, eq)] = arg.slice(eq + 1);
      } else {
        flags[arg.slice(2)] = true;
      }
    } else {
      positional.push(arg);
    }
  }
  return { command: positional[0] || 'help', positional, flags };
}

/**
 * Verifies PNG bytes have PNG signature and `IHDR` colorType === 2 (24-bit Truecolor RGB, no alpha).
 */
export function verifyPng24BitRgbBuffer(buf, label = 'image.png') {
  const pngSig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  if (!Buffer.isBuffer(buf) || buf.length < 33 || !buf.subarray(0, 8).equals(pngSig)) {
    throw new Error(`${label}: Not a valid PNG file`);
  }
  const chunkType = buf.subarray(12, 16).toString('ascii');
  if (chunkType !== 'IHDR') {
    throw new Error(`${label}: Missing PNG IHDR header`);
  }
  const width = buf.readUInt32BE(16);
  const height = buf.readUInt32BE(20);
  const bitDepth = buf.readUInt8(24);
  const colorType = buf.readUInt8(25); // 2 = Truecolor RGB (no alpha); 6 = RGBA
  if (bitDepth !== 8 || colorType !== 2) {
    throw new Error(
      `${label}: Must be 8-bit 24-bit RGB PNG (colorType=2, no alpha), got bitDepth=${bitDepth}, colorType=${colorType}`
    );
  }
  return { width, height, bitDepth, colorType };
}

/**
 * Pure Node.js ZIP Central Directory entry reader (cross-platform on Windows, Linux, and macOS
 * without relying on BSD `tar` vs GNU `tar`).
 */
export function listZipEntries(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 22) {
    throw new Error('Invalid ZIP/AAB buffer');
  }
  const minEocdOffset = Math.max(0, buf.length - 65557);
  let eocdOffset = -1;
  for (let i = buf.length - 22; i >= minEocdOffset; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocdOffset = i;
      break;
    }
  }
  if (eocdOffset < 0) {
    throw new Error('ZIP/AAB End of Central Directory (EOCD) signature not found');
  }
  const totalEntries = buf.readUInt16LE(eocdOffset + 10);
  const cdOffset = buf.readUInt32LE(eocdOffset + 16);
  const entries = [];
  let pos = cdOffset;
  for (let idx = 0; idx < totalEntries && pos + 46 <= buf.length; idx++) {
    if (buf.readUInt32LE(pos) !== 0x02014b50) {
      throw new Error(`Corrupt ZIP Central Directory header at offset ${pos}`);
    }
    const nameLen = buf.readUInt16LE(pos + 28);
    const extraLen = buf.readUInt16LE(pos + 30);
    const commentLen = buf.readUInt16LE(pos + 32);
    entries.push(buf.subarray(pos + 46, pos + 46 + nameLen).toString('utf8'));
    pos += 46 + nameLen + extraLen + commentLen;
  }
  return entries;
}

/**
 * Verifies `.aab` size, ZIP structure, and embedded R8 `proguard.map` (works on unsigned keyless CI AABs too).
 */
export function verifyAabStructure(aabPath) {
  if (!fs.existsSync(aabPath)) {
    throw new Error(`AAB file not found: ${aabPath}`);
  }
  const buf = fs.readFileSync(aabPath);
  if (buf.length < 500_000) {
    throw new Error(`AAB file suspiciously small (${buf.length} bytes): ${aabPath}`);
  }
  const entries = listZipEntries(buf);
  if (!entries.includes('BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map')) {
    throw new Error(`AAB is missing embedded R8 mapping (BUNDLE-METADATA/.../proguard.map): ${aabPath}`);
  }
  const hasNativeDebugSymbols = entries.some((e) =>
    e.startsWith('BUNDLE-METADATA/com.android.tools.build.debugsymbols/')
  );
  const fileSha256 = crypto.createHash('sha256').update(buf).digest('hex');
  return {
    sizeBytes: buf.length,
    aabSha256: fileSha256,
    hasEmbeddedProguardMap: true,
    hasNativeDebugSymbols
  };
}

/**
 * Cryptographically verifies an `.aab` bundle's signing certificate SHA-256 and embedded R8 mapping.
 */
export function verifyAabBundleIntegrity(aabPath) {
  const struct = verifyAabStructure(aabPath);

  // Verify signing certificate SHA-256 via JDK keytool
  const javaHome = process.env.JAVA_HOME || 'C:/Program Files/Android/Android Studio/jbr';
  const keytoolCandidates = [
    path.join(javaHome, 'bin', process.platform === 'win32' ? 'keytool.exe' : 'keytool'),
    'keytool'
  ];
  const keytoolBin = keytoolCandidates.find((c) => c === 'keytool' || fs.existsSync(c)) || 'keytool';
  const certOut = execFileSync(keytoolBin, ['-printcert', '-jarfile', aabPath], {
    encoding: 'utf8',
    timeout: 30000
  });
  const shaMatch = certOut.match(/SHA256:\s*([0-9A-F:]{95})/i);
  if (!shaMatch) {
    throw new Error(`AAB appears unsigned or missing SHA-256 certificate in keytool output: ${aabPath}`);
  }
  const actualSha = shaMatch[1].replace(/:/g, '').toUpperCase();
  if (actualSha !== EXPECTED_CERT_SHA256) {
    throw new Error(
      `AAB signing certificate mismatch!\n  Expected: ${EXPECTED_CERT_SHA256}\n  Actual:   ${actualSha}`
    );
  }

  return {
    sizeBytes: struct.sizeBytes,
    certSha256: actualSha,
    aabSha256: struct.aabSha256,
    hasEmbeddedProguardMap: struct.hasEmbeddedProguardMap,
    hasNativeDebugSymbols: struct.hasNativeDebugSymbols
  };
}

/**
 * Checks whether the public Play Store listing is live (HTTP 200) vs still in initial pre-launch review (HTTP 404).
 */
export async function checkPublicPlayStoreLive(fetchImpl = fetch) {
  const res = await fetchImpl(PUBLIC_STORE_URL, { method: 'GET', redirect: 'follow' });
  return { live: res.status === 200, status: res.status };
}

/**
 * Enforces the Initial Review Queue Lockout so automated scripts cannot disturb `v1.2.2` while in initial review.
 */
export async function enforceReviewQueueSafetyGate({ isDryRun, overrideInitialReviewLock, fetchImpl = fetch }) {
  if (isDryRun || overrideInitialReviewLock) return;
  const pub = await checkPublicPlayStoreLive(fetchImpl);
  if (!pub.live) {
    throw new Error(
      `SAFETY LOCKOUT: ${PACKAGE_NAME} is not yet live on public Google Play (HTTP ${pub.status} — initial Production review in progress). ` +
        `Committing Play API edits right now could disturb your place in Google's initial review queue. ` +
        `Use '--dry-run' to validate safely, or pass '--override-initial-review-lock' if intentionally updating an unlaunched release.`
    );
  }
}

/**
 * Resolves the vault-scoped 1Password Service Account token from env or Windows DPAPI (`CurrentUser`).
 */
function loadScopedOpServiceAccountToken(dpapiPath = DEFAULT_DPAPI_PATH) {
  if (process.env.GAMEDAY_OP_SERVICE_ACCOUNT_TOKEN) {
    return process.env.GAMEDAY_OP_SERVICE_ACCOUNT_TOKEN.trim();
  }
  if (!fs.existsSync(dpapiPath)) {
    throw new Error(
      `Missing DPAPI token at ${dpapiPath} (and GAMEDAY_OP_SERVICE_ACCOUNT_TOKEN is unset). ` +
        `Run the one-time vault provisioning script first.`
    );
  }
  if (process.platform !== 'win32') {
    throw new Error('DPAPI decryption requires Windows; set GAMEDAY_OP_SERVICE_ACCOUNT_TOKEN in Linux/macOS CI.');
  }
  const dpapiCipher = fs.readFileSync(dpapiPath, 'utf8').trim();
  return execFileSync(
    'powershell.exe',
    [
      '-NoProfile',
      '-NonInteractive',
      '-Command',
      '$enc = [Console]::In.ReadToEnd().Trim(); $sec = ConvertTo-SecureString -String $enc; [System.Net.NetworkCredential]::new("", $sec).Password'
    ],
    {
      input: Buffer.from(dpapiCipher, 'utf8'),
      encoding: 'utf8',
      stdio: ['pipe', 'pipe', 'pipe'],
      timeout: 15000
    }
  ).trim();
}

/**
 * Loads GCP Service Account credentials strictly in-memory via 1Password CLI (`GameDay` vault)
 * and exchanges an RS256 signed JWT for a short-lived Google OAuth2 access token.
 */
export async function mintGooglePlayAccessToken({
  scopes = [
    'https://www.googleapis.com/auth/androidpublisher',
    'https://www.googleapis.com/auth/playdeveloperreporting'
  ],
  dpapiPath = DEFAULT_DPAPI_PATH,
  fetchImpl = fetch
} = {}) {
  const opToken = loadScopedOpServiceAccountToken(dpapiPath);
  const rawJson = execFileSync(
    'op',
    ['document', 'get', OP_DOCUMENT_TITLE, '--vault', OP_VAULT_NAME],
    {
      env: { ...process.env, OP_SERVICE_ACCOUNT_TOKEN: opToken },
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      timeout: 30000
    }
  );
  const sa = JSON.parse(rawJson);
  if (!sa.client_email || !sa.private_key) {
    throw new Error('Invalid GCP Service Account JSON retrieved from 1Password GameDay vault');
  }

  const nowSec = Math.floor(Date.now() / 1000);
  const headerB64 = Buffer.from(JSON.stringify({ alg: 'RS256', typ: 'JWT', kid: sa.private_key_id })).toString('base64url');
  const payloadB64 = Buffer.from(
    JSON.stringify({
      iss: sa.client_email,
      scope: scopes.join(' '),
      aud: sa.token_uri || 'https://oauth2.googleapis.com/token',
      iat: nowSec,
      exp: nowSec + 3600
    })
  ).toString('base64url');

  const signingInput = `${headerB64}.${payloadB64}`;
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(signingInput);
  signer.end();
  const signatureB64 = signer.sign(sa.private_key).toString('base64url');
  const assertion = `${signingInput}.${signatureB64}`;

  // Clear private key string reference immediately
  sa.private_key = '';

  const tokenRes = await fetchImpl('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion
    })
  });
  if (!tokenRes.ok) {
    const errTxt = await tokenRes.text();
    throw new Error(`Google OAuth2 token exchange failed (${tokenRes.status}): ${errTxt}`);
  }
  const tokenJson = await tokenRes.json();
  return { accessToken: tokenJson.access_token, serviceAccountEmail: sa.client_email };
}

async function playApiFetch(accessToken, url, { method = 'GET', body = undefined, contentType = 'application/json', fetchImpl = fetch } = {}) {
  const headers = { Authorization: `Bearer ${accessToken}` };
  let payload = body;
  if (body !== undefined && !Buffer.isBuffer(body) && typeof body !== 'string') {
    headers['Content-Type'] = contentType;
    payload = JSON.stringify(body);
  } else if (body !== undefined) {
    headers['Content-Type'] = contentType;
  }
  const res = await fetchImpl(url, { method, headers, body: payload });
  const text = await res.text();
  if (!res.ok) {
    const err = new Error(`Play API ${method} ${url} -> HTTP ${res.status}: ${text.slice(0, 600)}`);
    err.status = res.status;
    throw err;
  }
  return text ? JSON.parse(text) : {};
}

/**
 * Runs an `androidpublisher v3` AppEdit transaction safely:
 * - Always deletes temporary edits on read-only / dry-run / error paths!
 * - Calls `:validate` on mutating dry-runs (`validate: true, commit: false`) AND before `:commit`!
 */
export async function withPlayAppEdit(
  accessToken,
  { commit = false, validate = commit, changesNotSentForReview = false, fetchImpl = fetch },
  fn
) {
  const edit = await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits`, {
    method: 'POST',
    body: {},
    fetchImpl
  });
  const editId = edit.id;
  let committed = false;
  try {
    const result = await fn(editId);
    if (validate || commit) {
      await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}:validate`, {
        method: 'POST',
        fetchImpl
      });
    }
    if (commit) {
      const qs = changesNotSentForReview ? '?changesNotSentForReview=true' : '';
      await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}:commit${qs}`, {
        method: 'POST',
        fetchImpl
      });
      committed = true;
    }
    return result;
  } finally {
    if (!committed) {
      try {
        await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}`, {
          method: 'DELETE',
          fetchImpl
        });
      } catch {}
    }
  }
}

async function cmdStatus() {
  const [{ accessToken, serviceAccountEmail }, publicStore] = await Promise.all([
    mintGooglePlayAccessToken(),
    checkPublicPlayStoreLive()
  ]);

  const snapshot = await withPlayAppEdit(accessToken, { commit: false }, async (editId) => {
    const [details, tracksResp, listingsResp] = await Promise.all([
      playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/details`),
      playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks`),
      playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/listings`)
    ]);
    return {
      details,
      tracks: (tracksResp.tracks || []).map((t) => ({
        track: t.track,
        releases: (t.releases || []).map((r) => ({
          name: r.name,
          status: r.status,
          versionCodes: r.versionCodes,
          userFraction: r.userFraction
        }))
      })),
      listings: (listingsResp.listings || []).map((l) => ({
        language: l.language,
        title: l.title,
        shortDescription: l.shortDescription
      }))
    };
  });

  console.log(
    JSON.stringify(
      {
        packageName: PACKAGE_NAME,
        authenticatedAs: serviceAccountEmail,
        publicStoreRetailLive: publicStore.live,
        publicStoreHttpStatus: publicStore.status,
        ...snapshot
      },
      null,
      2
    )
  );
}

async function cmdVitals() {
  const { accessToken } = await mintGooglePlayAccessToken();
  const [crashSet, anrSet] = await Promise.all([
    playApiFetch(accessToken, `${REPORTING_BASE}/crashRateMetricSet`).catch((e) => ({ note: e.message })),
    playApiFetch(accessToken, `${REPORTING_BASE}/anrRateMetricSet`).catch((e) => ({ note: e.message }))
  ]);
  console.log(JSON.stringify({ packageName: PACKAGE_NAME, crashRateMetricSet: crashSet, anrRateMetricSet: anrSet }, null, 2));
}

async function cmdReviews() {
  const { accessToken } = await mintGooglePlayAccessToken();
  const reviews = await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/reviews`);
  console.log(JSON.stringify(reviews, null, 2));
}

/**
 * Pure aggregator separating human GitHub `.apk` downloads from automated `.apk.sha256` checksum fetches,
 * and summarizing Crashlytics + Play Vitals + GA4 device/OS/session telemetry.
 */
export function summarizeGithubReleaseDownloads(releases = []) {
  let totalApkDownloads = 0;
  let totalSha256Fetches = 0;
  const byRelease = releases.map((rel) => {
    let apkDownloads = 0;
    let sha256Fetches = 0;
    for (const asset of rel.assets || []) {
      const name = String(asset?.name || '');
      const count = Number(asset?.download_count || 0);
      if (name.endsWith('.apk')) {
        apkDownloads += count;
      } else if (name.endsWith('.sha256')) {
        sha256Fetches += count;
      }
    }
    totalApkDownloads += apkDownloads;
    totalSha256Fetches += sha256Fetches;
    return {
      tag: rel.tag_name,
      publishedAt: rel.published_at,
      apkDownloads,
      sha256ChecksumFetches: sha256Fetches
    };
  });
  return {
    releaseCount: releases.length,
    totalHumanApkDownloads: totalApkDownloads,
    totalAutomatedSha256Fetches: totalSha256Fetches,
    latestRelease: byRelease[0] || null,
    recentReleases: byRelease.slice(0, 6)
  };
}

function tryMintGcloudAccessToken() {
  const winSdkBin = path.join(
    process.env.LOCALAPPDATA || '',
    'Google',
    'Cloud SDK',
    'google-cloud-sdk',
    'bin',
    'gcloud.cmd'
  );
  const cmd = process.platform === 'win32' && fs.existsSync(winSdkBin) ? `"${winSdkBin}" auth print-access-token` : 'gcloud auth print-access-token';
  try {
    const out = execSync(cmd, {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
      timeout: 10000
    }).trim();
    if (out) return out;
  } catch {}
  return null;
}

export function summarizeCrashlyticsEditionReports({
  summary,
  versions,
  devices,
  oses,
  fatalIssues,
  nonFatalIssues,
  anrIssues
}) {
  if (summary.status === 404) {
    return {
      available: true,
      initialized: false,
      note: 'No v1.3.2+ Crashlytics session heartbeat received for this flavor yet.'
    };
  }
  if (summary.status !== 200) {
    return {
      available: false,
      initialized: null,
      status: summary.status,
      error: summary.data?.error?.message || summary.error || `Crashlytics appSummary failed (HTTP ${summary.status})`
    };
  }
  const m = summary.data?.groups?.[0]?.metrics?.[0] || {};
  const subGroupOrNull = (rep) => (rep?.status === 200 ? rep.data?.groups || [] : null);
  const subErrors = {};
  for (const [key, rep] of [
    ['fatalIssues', fatalIssues],
    ['nonFatalIssues', nonFatalIssues],
    ['anrIssues', anrIssues],
    ['devices', devices],
    ['operatingSystems', oses],
    ['versions', versions]
  ]) {
    if (rep && rep.status !== 200) {
      subErrors[key] = {
        status: rep.status,
        message: rep.data?.error?.message || rep.error || `HTTP ${rep.status}`
      };
    }
  }
  return {
    available: Object.keys(subErrors).length === 0,
    initialized: true,
    totalUsersCount: Number(m.totalUsersCount || 0),
    totalSessionsCount: Number(m.totalSessionsCount || 0),
    crashFreeUsersPercentage: m.crashFreeUsersPercentage ?? 100,
    crashFreeSessionsPercentage: m.crashFreeSessionsPercentage ?? 100,
    errorEventsCount: Number(m.eventsCount || 0),
    fatalIssueGroups: subGroupOrNull(fatalIssues),
    nonFatalIssueGroups: subGroupOrNull(nonFatalIssues),
    anrIssueGroups: subGroupOrNull(anrIssues),
    errorDevices: subGroupOrNull(devices),
    errorOperatingSystems: subGroupOrNull(oses),
    errorVersions: subGroupOrNull(versions),
    ...(Object.keys(subErrors).length > 0 ? { errors: subErrors } : {})
  };
}

export function summarizeGooglePlayTelemetry({
  storeHtmlOk = true,
  storeHtmlStatus = 200,
  storeHtmlError = null,
  downloadBuckets = [],
  reviewsResp = {},
  errorIssuesResp = {},
  anomaliesResp = {}
} = {}) {
  const errors = {};
  if (!storeHtmlOk || storeHtmlError) {
    errors.publicStoreHtml = {
      status: storeHtmlStatus ?? null,
      message: storeHtmlError || `Public Play Store listing returned HTTP ${storeHtmlStatus}`
    };
  }
  if (reviewsResp?.error) {
    errors.publicReviews = {
      status: reviewsResp.status ?? null,
      message: reviewsResp.error
    };
  }
  if (errorIssuesResp?.error) {
    errors.vitalsErrorIssues = {
      status: errorIssuesResp.status ?? null,
      message: errorIssuesResp.error
    };
  }
  if (anomaliesResp?.error) {
    errors.vitalsAnomalies = {
      status: anomaliesResp.status ?? null,
      message: anomaliesResp.error
    };
  }

  return {
    packageName: PACKAGE_NAME,
    available: Object.keys(errors).length === 0,
    publicDownloadBucket: !storeHtmlOk || storeHtmlError ? null : downloadBuckets[0] || 'unknown',
    publicReviewsCount: reviewsResp?.error ? null : (reviewsResp?.reviews || []).length,
    vitalsErrorIssuesCount: errorIssuesResp?.error ? null : (errorIssuesResp?.errorIssues || []).length,
    vitalsAnomaliesCount: anomaliesResp?.error ? null : (anomaliesResp?.anomalies || []).length,
    ...(Object.keys(errors).length > 0 ? { errors } : {})
  };
}

async function queryCrashlyticsEdition(gcloudToken, appId, startIso, endIso) {
  const encApp = encodeURIComponent(appId);
  const base = `https://firebasecrashlytics.googleapis.com/v1alpha/projects/${FIREBASE_PROJECT_NUMBER}/apps/${encApp}/reports`;
  const headers = {
    Authorization: `Bearer ${gcloudToken}`,
    'x-goog-user-project': FIREBASE_PROJECT_ID
  };
  const getRep = async (name, extra = {}) => {
    const qs = new URLSearchParams({
      'filter.interval.startTime': startIso,
      'filter.interval.endTime': endIso,
      ...extra
    });
    try {
      const res = await fetch(`${base}/${name}?${qs}`, { headers });
      const json = await res.json().catch(() => null);
      return { status: res.status, data: json };
    } catch (e) {
      return { status: null, data: null, error: e.message };
    }
  };

  const [summary, versions, devices, oses, fatalIssues, nonFatalIssues, anrIssues] = await Promise.all([
    getRep('appSummary'),
    getRep('topVersions', { pageSize: '10' }),
    getRep('topAndroidDevices', { pageSize: '10' }),
    getRep('topOperatingSystems', { pageSize: '10' }),
    getRep('topIssues', { 'filter.issue.errorTypes': 'FATAL', pageSize: '10' }),
    getRep('topIssues', { 'filter.issue.errorTypes': 'NON_FATAL', pageSize: '10' }),
    getRep('topIssues', { 'filter.issue.errorTypes': 'ANR', pageSize: '10' })
  ]);

  return summarizeCrashlyticsEditionReports({
    summary,
    versions,
    devices,
    oses,
    fatalIssues,
    nonFatalIssues,
    anrIssues
  });
}

export function summarizeGa4PropertyReports({ propertyId, totals, byDevice, byOs, byVersion, byEvent }) {
  const errors = {};
  for (const [key, rep] of [
    ['totalsByStream', totals],
    ['devices', byDevice],
    ['operatingSystems', byOs],
    ['appVersions', byVersion],
    ['events', byEvent]
  ]) {
    if (!rep || rep.status !== 200) {
      errors[key] = {
        status: rep?.status ?? null,
        message: rep?.error || `GA4 ${key} report failed`
      };
    }
  }
  return {
    linked: true,
    available: Object.keys(errors).length === 0,
    propertyId,
    totalsByStream: totals,
    devices: byDevice,
    operatingSystems: byOs,
    appVersions: byVersion,
    events: byEvent,
    ...(Object.keys(errors).length > 0 ? { errors } : {})
  };
}

export function evaluateTelemetryAuditHealth({
  googlePlay,
  githubDirectReleases,
  firebaseCrashlytics,
  bigQuerySandbox,
  googleAnalytics4
}) {
  const degradedSources = [];
  const pendingSources = [];
  if (!googlePlay?.available) degradedSources.push('googlePlay');
  if (!githubDirectReleases?.available) degradedSources.push('githubDirectReleases');
  if (!firebaseCrashlytics?.available) degradedSources.push('firebaseCrashlytics');
  if (!bigQuerySandbox?.available) {
    if (bigQuerySandbox?.exportStatus === 'EXPORT_PENDING_NOT_VERIFIED') {
      pendingSources.push('bigQuerySandbox');
    } else {
      degradedSources.push('bigQuerySandbox');
    }
  }
  if (!googleAnalytics4?.available) degradedSources.push('googleAnalytics4');

  const status =
    degradedSources.length > 0
      ? 'DEGRADED'
      : pendingSources.length > 0
        ? 'EXPORT_PENDING_NOT_VERIFIED'
        : 'OK';

  return {
    status,
    degradedSources,
    pendingSources,
    exitCode: status === 'OK' ? 0 : 1
  };
}

async function queryGa4PropertyTelemetry(analyticsBearerToken, explicitPropertyId, { startIso, endIso }) {
  const propertyId = String(explicitPropertyId || DEFAULT_GA4_PROPERTY_ID).replace(/^properties\//, '');
  const startDate = startIso.slice(0, 10);
  const endDate = endIso.slice(0, 10);
  const headers = {
    Authorization: `Bearer ${analyticsBearerToken}`,
    'Content-Type': 'application/json'
  };

  const runReport = async (dimensions, metrics) => {
    try {
      const res = await fetch(`https://analyticsdata.googleapis.com/v1beta/properties/${propertyId}:runReport`, {
        method: 'POST',
        headers,
        body: JSON.stringify({
          dateRanges: [{ startDate, endDate }],
          dimensions: dimensions.map((name) => ({ name })),
          metrics: metrics.map((name) => ({ name })),
          limit: 25
        })
      });
      const json = await res.json().catch(() => null);
      if (!res.ok) return { status: res.status, error: json?.error?.message || 'GA4 query failed' };
      return {
        status: 200,
        rows: (json?.rows || []).map((r) => ({
          dimensions: (r.dimensionValues || []).map((d) => d.value),
          metrics: (r.metricValues || []).map((m) => m.value)
        }))
      };
    } catch (e) {
      return { status: null, error: e.message };
    }
  };

  const [totals, byDevice, byOs, byVersion, byEvent] = await Promise.all([
    runReport(['streamName'], ['activeUsers', 'sessions', 'newUsers', 'eventCount']),
    runReport(['mobileDeviceBranding', 'mobileDeviceMarketingName', 'mobileDeviceModel'], ['activeUsers', 'sessions']),
    runReport(['operatingSystemWithVersion'], ['activeUsers', 'sessions']),
    runReport(['appVersion'], ['activeUsers', 'sessions']),
    runReport(['eventName'], ['eventCount', 'totalUsers'])
  ]);

  return summarizeGa4PropertyReports({ propertyId, totals, byDevice, byOs, byVersion, byEvent });
}

export function buildGa4BigQuerySummaryRequest({ projectId = FIREBASE_PROJECT_ID, datasetId, startIso, endIso }) {
  if (!/^analytics_[0-9]+$/.test(String(datasetId || ''))) {
    throw new Error(`Invalid GA4 BigQuery dataset identifier: ${datasetId}`);
  }
  const startMs = Date.parse(startIso);
  const endMs = Date.parse(endIso);
  if (!Number.isFinite(startMs) || !Number.isFinite(endMs) || startMs > endMs) {
    throw new Error(`Invalid telemetry interval: ${startIso} .. ${endIso}`);
  }
  const startSuffix = new Date(startMs).toISOString().slice(0, 10).replace(/-/g, '');
  const endSuffix = new Date(endMs).toISOString().slice(0, 10).replace(/-/g, '');
  const startMicros = String(Math.trunc(startMs * 1000));
  const endMicros = String(Math.trunc(endMs * 1000));

  const query = `
    SELECT
      app_info.id AS package_name,
      app_info.version AS app_version,
      device.mobile_brand_name AS brand,
      device.mobile_marketing_name AS marketing_name,
      device.mobile_model_name AS model,
      device.operating_system_version AS os_version,
      COUNT(DISTINCT user_pseudo_id) AS users,
      COUNTIF(event_name = 'session_start') AS sessions,
      COUNTIF(event_name = 'first_open') AS first_opens
    FROM \`${projectId}.${datasetId}.events_*\`
    WHERE _TABLE_SUFFIX BETWEEN @startSuffix AND @endSuffix
      AND event_timestamp BETWEEN @startMicros AND @endMicros
    GROUP BY 1, 2, 3, 4, 5, 6
    ORDER BY sessions DESC
    LIMIT 25
  `;

  return {
    query,
    useLegacySql: false,
    timeoutMs: 10000,
    parameterMode: 'NAMED',
    queryParameters: [
      { name: 'startSuffix', parameterType: { type: 'STRING' }, parameterValue: { value: startSuffix } },
      { name: 'endSuffix', parameterType: { type: 'STRING' }, parameterValue: { value: endSuffix } },
      { name: 'startMicros', parameterType: { type: 'INT64' }, parameterValue: { value: startMicros } },
      { name: 'endMicros', parameterType: { type: 'INT64' }, parameterValue: { value: endMicros } }
    ]
  };
}

export function summarizeBigQueryGa4Export({
  datasetIds = [],
  queryAttempted = false,
  queryOk = false,
  queryStatus = null,
  queryJson = null,
  queryError = null
} = {}) {
  const gaDataset = datasetIds.find((id) => /^analytics_[0-9]+$/.test(id));
  if (!gaDataset) {
    return {
      available: false,
      exportStatus: 'EXPORT_PENDING_NOT_VERIFIED',
      linkedDatasets: datasetIds,
      ga4BigQueryBreakdown: null,
      note: 'Export pending / not verified: BigQuery GA4 daily export linked in Firebase; dataset analytics_569551036 materializes on first overnight UTC export.'
    };
  }
  if (!queryAttempted) {
    return {
      available: false,
      exportStatus: 'EXPORT_PENDING_NOT_VERIFIED',
      linkedDatasets: datasetIds,
      ga4BigQueryBreakdown: null,
      note: 'Export pending / not verified: BigQuery GA4 query not executed.'
    };
  }
  if (queryError) {
    return {
      available: false,
      exportStatus: 'ERROR',
      linkedDatasets: datasetIds,
      ga4BigQueryBreakdown: null,
      status: queryStatus,
      error: queryError
    };
  }
  const errMsg = String(queryJson?.error?.message || '');
  if (queryOk && queryJson?.jobComplete !== false) {
    const cols = (queryJson?.schema?.fields || []).map((f) => f.name);
    const rows = (queryJson?.rows || []).map((r) => {
      const obj = {};
      (r.f || []).forEach((cell, i) => {
        obj[cols[i] || `col_${i}`] = cell.v;
      });
      return obj;
    });
    return {
      available: true,
      exportStatus: 'VERIFIED',
      linkedDatasets: datasetIds,
      ga4BigQueryBreakdown: rows
    };
  }
  if (/not found|does not match any table/i.test(errMsg)) {
    return {
      available: false,
      exportStatus: 'EXPORT_PENDING_NOT_VERIFIED',
      linkedDatasets: datasetIds,
      ga4BigQueryBreakdown: null,
      note: 'Export pending / not verified: BigQuery GA4 dataset exists, waiting on first overnight UTC events_YYYYMMDD table.'
    };
  }
  return {
    available: false,
    exportStatus: 'ERROR',
    linkedDatasets: datasetIds,
    ga4BigQueryBreakdown: null,
    status: queryStatus,
    error: errMsg || (queryOk ? 'BigQuery query timed out before completion' : `BigQuery query HTTP ${queryStatus}`)
  };
}

async function queryBigQueryDatasetsAndGa4Summary(gcloudToken, { startIso, endIso }) {
  const headers = {
    Authorization: `Bearer ${gcloudToken}`,
    'x-goog-user-project': FIREBASE_PROJECT_ID,
    'Content-Type': 'application/json'
  };
  let dsRes;
  try {
    dsRes = await fetch(
      `https://bigquery.googleapis.com/bigquery/v2/projects/${FIREBASE_PROJECT_ID}/datasets`,
      { headers: { Authorization: `Bearer ${gcloudToken}`, 'x-goog-user-project': FIREBASE_PROJECT_ID } }
    );
  } catch (e) {
    return { available: false, exportStatus: 'ERROR', status: null, error: e.message };
  }
  const dsJson = await dsRes.json().catch(() => null);
  if (!dsRes.ok) {
    return {
      available: false,
      exportStatus: 'ERROR',
      status: dsRes.status,
      error: dsJson?.error?.message || `BigQuery datasets query failed (HTTP ${dsRes.status})`
    };
  }
  const datasetIds = (dsJson?.datasets || []).map((d) => d.datasetReference?.datasetId).filter(Boolean);
  const gaDataset = datasetIds.find((id) => /^analytics_[0-9]+$/.test(id));
  if (!gaDataset) {
    return summarizeBigQueryGa4Export({ datasetIds, queryAttempted: false });
  }

  const queryPayload = buildGa4BigQuerySummaryRequest({
    projectId: FIREBASE_PROJECT_ID,
    datasetId: gaDataset,
    startIso,
    endIso
  });
  try {
    const qRes = await fetch(
      `https://bigquery.googleapis.com/bigquery/v2/projects/${FIREBASE_PROJECT_ID}/queries`,
      {
        method: 'POST',
        headers,
        body: JSON.stringify(queryPayload)
      }
    );
    const qJson = await qRes.json().catch(() => null);
    return summarizeBigQueryGa4Export({
      datasetIds,
      queryAttempted: true,
      queryOk: qRes.ok,
      queryStatus: qRes.status,
      queryJson: qJson
    });
  } catch (e) {
    return summarizeBigQueryGa4Export({
      datasetIds,
      queryAttempted: true,
      queryOk: false,
      queryStatus: null,
      queryError: e.message
    });
  }
}

async function cmdTelemetry(flags) {
  const days = Math.max(1, Math.min(90, Number(flags.days || 30) || 30));
  const now = new Date();
  const start = new Date(now.getTime() - days * 24 * 3600 * 1000);
  const startIso = start.toISOString().replace(/\.\d{3}Z$/, 'Z');
  const endIso = now.toISOString().replace(/\.\d{3}Z$/, 'Z');

  const [{ accessToken: playToken }, storeHtmlResult, ghReleasesResult] = await Promise.all([
    mintGooglePlayAccessToken({
      scopes: [
        'https://www.googleapis.com/auth/androidpublisher',
        'https://www.googleapis.com/auth/playdeveloperreporting',
        'https://www.googleapis.com/auth/analytics.readonly'
      ]
    }),
    fetch(`${PUBLIC_STORE_URL}&hl=en_US&gl=US`)
      .then(async (res) => ({ ok: res.ok, status: res.status, text: await res.text(), error: null }))
      .catch((e) => ({ ok: false, status: null, text: '', error: e.message })),
    fetch('https://api.github.com/repos/GinoMotisko/mfl-gameday-live/releases?per_page=30', {
      headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'gameday-play-publish-telemetry' }
    })
      .then(async (res) => {
        const json = await res.json().catch(() => null);
        return res.ok
          ? { ok: true, status: res.status, releases: Array.isArray(json) ? json : [], error: null }
          : { ok: false, status: res.status, releases: null, error: json?.message || `GitHub API HTTP ${res.status}` };
      })
      .catch((e) => ({ ok: false, status: null, releases: null, error: e.message }))
  ]);

  const downloadBuckets = storeHtmlResult.ok
    ? [...new Set([...storeHtmlResult.text.matchAll(/"([0-9][0-9,]*\+)"/g)].map((m) => m[1]))]
    : [];

  const capturePlayErr = (e) => ({ error: e.message, status: e.status ?? null });
  const [errorIssues, anomalies, reviews] = await Promise.all([
    playApiFetch(playToken, `${REPORTING_BASE}/errorIssues:search?pageSize=25`).catch(capturePlayErr),
    playApiFetch(playToken, `${REPORTING_BASE}/anomalies`).catch(capturePlayErr),
    playApiFetch(playToken, `${ANDROID_PUBLISHER_BASE}/reviews`).catch(capturePlayErr)
  ]);

  const gcloudToken = tryMintGcloudAccessToken();
  let crashlytics = { available: false, note: 'gcloud CLI not signed in — skipped Firebase Crashlytics query' };
  let bigQuery = { available: false, note: 'gcloud CLI not signed in — skipped BigQuery dataset query' };
  const [ga4Data, crashData, bqData] = await Promise.all([
    queryGa4PropertyTelemetry(playToken, flags['ga-property'], { startIso, endIso }),
    gcloudToken
      ? Promise.all([
          queryCrashlyticsEdition(gcloudToken, FIREBASE_APP_IDS.playStore, startIso, endIso),
          queryCrashlyticsEdition(gcloudToken, FIREBASE_APP_IDS.direct, startIso, endIso)
        ])
      : Promise.resolve(null),
    gcloudToken ? queryBigQueryDatasetsAndGa4Summary(gcloudToken, { startIso, endIso }) : Promise.resolve(null)
  ]);
  if (crashData) {
    crashlytics = {
      available: Boolean(crashData[0]?.available && crashData[1]?.available),
      playStore: crashData[0],
      direct: crashData[1]
    };
  }
  if (bqData) {
    bigQuery = bqData;
  }
  const ga4 = ga4Data;

  const googlePlay = summarizeGooglePlayTelemetry({
    storeHtmlOk: storeHtmlResult.ok,
    storeHtmlStatus: storeHtmlResult.status,
    storeHtmlError: storeHtmlResult.error,
    downloadBuckets,
    reviewsResp: reviews,
    errorIssuesResp: errorIssues,
    anomaliesResp: anomalies
  });

  const githubDirectReleases = ghReleasesResult.ok
    ? { available: true, ...summarizeGithubReleaseDownloads(ghReleasesResult.releases) }
    : {
        available: false,
        status: ghReleasesResult.status,
        error: ghReleasesResult.error,
        totalHumanApkDownloads: null,
        totalAutomatedSha256Fetches: null
      };

  const health = evaluateTelemetryAuditHealth({
    googlePlay,
    githubDirectReleases,
    firebaseCrashlytics: crashlytics,
    bigQuerySandbox: bigQuery,
    googleAnalytics4: ga4
  });

  if (health.exitCode !== 0 && !flags['allow-partial']) {
    process.exitCode = health.exitCode;
  }

  console.log(
    JSON.stringify(
      {
        status: health.status,
        degradedSources: health.degradedSources,
        pendingSources: health.pendingSources,
        window: { days, startIso, endIso },
        googlePlay,
        githubDirectReleases,
        firebaseCrashlytics: crashlytics,
        bigQuerySandbox: bigQuery,
        googleAnalytics4: ga4
      },
      null,
      2
    )
  );
}

async function cmdUploadInternal(flags) {
  const aabPath = path.resolve(flags.aab || 'app/build/outputs/bundle/playStoreRelease/app-playStore-release.aab');
  const targetTrack = String(flags.track || 'internal');
  const isDryRun = Boolean(flags['dry-run']);
  const rollout = validateRolloutFraction(flags.rollout);
  const updatePriority = validateUpdatePriority(flags['update-priority']);
  const notes = String(flags.notes || 'Bug fixes, audio engine improvements, and UI polish.');

  const integrity = verifyAabBundleIntegrity(aabPath);
  console.log('[preflight] AAB integrity verified:', integrity);

  await enforceReviewQueueSafetyGate({
    isDryRun,
    overrideInitialReviewLock: Boolean(flags['override-initial-review-lock'])
  });

  const { accessToken } = await mintGooglePlayAccessToken();
  const aabBytes = fs.readFileSync(aabPath);

  const outcome = await withPlayAppEdit(accessToken, { validate: true, commit: !isDryRun }, async (editId) => {
    const bundle = await playApiFetch(
      accessToken,
      `${ANDROID_PUBLISHER_UPLOAD}/edits/${editId}/bundles?uploadType=media`,
      {
        method: 'POST',
        body: aabBytes,
        contentType: 'application/octet-stream'
      }
    );
    const versionCode = String(bundle.versionCode);
    const existingTrack =
      rollout < 1.0
        ? await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${targetTrack}`).catch(() => ({
            releases: []
          }))
        : { releases: [] };
    const trackPayload = buildTrackReleaseUpdate({
      track: targetTrack,
      existingReleases: existingTrack.releases || [],
      versionCodes: [versionCode],
      rollout,
      updatePriority,
      releaseName: `${versionCode} (${flags['version-name'] || 'release'})`,
      notesText: notes
    });
    await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${targetTrack}`, {
      method: 'PUT',
      body: trackPayload
    });
    return {
      mode: isDryRun ? 'DRY_RUN_VALIDATED_AND_DISCARDED' : `COMMITTED_TO_${targetTrack.toUpperCase()}`,
      track: targetTrack,
      bundle
    };
  });

  console.log(JSON.stringify(outcome, null, 2));
}

async function cmdPromote(flags) {
  const fromTrack = String(flags.from || 'internal');
  const toTrack = String(flags.to || 'production');
  const isDryRun = Boolean(flags['dry-run']);
  const rollout = validateRolloutFraction(flags.rollout);

  await enforceReviewQueueSafetyGate({
    isDryRun,
    overrideInitialReviewLock: Boolean(flags['override-initial-review-lock'])
  });

  const { accessToken } = await mintGooglePlayAccessToken();
  const outcome = await withPlayAppEdit(accessToken, { validate: true, commit: !isDryRun }, async (editId) => {
    const [src, dst] = await Promise.all([
      playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${fromTrack}`),
      rollout < 1.0
        ? playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${toTrack}`).catch(() => ({ releases: [] }))
        : Promise.resolve({ releases: [] })
    ]);
    const latestRelease = (src.releases || []).find((r) => r.status === 'completed' || r.status === 'inProgress') || (src.releases || [])[0];
    if (!latestRelease?.versionCodes?.length) {
      throw new Error(`No active versionCodes found on source track '${fromTrack}'`);
    }
    const explicitPriority =
      flags['update-priority'] !== undefined
        ? validateUpdatePriority(flags['update-priority'])
        : validateUpdatePriority(latestRelease.inAppUpdatePriority ?? 0);
    const trackPayload = buildTrackReleaseUpdate({
      track: toTrack,
      existingReleases: dst.releases || [],
      versionCodes: latestRelease.versionCodes,
      rollout,
      updatePriority: explicitPriority,
      notesText: flags.notes ? String(flags.notes) : undefined,
      fallbackReleaseNotes: latestRelease.releaseNotes || []
    });
    await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${toTrack}`, {
      method: 'PUT',
      body: trackPayload
    });
    return {
      mode: isDryRun ? 'DRY_RUN_VALIDATED_AND_DISCARDED' : 'COMMITTED_PROMOTION',
      fromTrack,
      toTrack,
      releases: trackPayload.releases
    };
  });

  console.log(JSON.stringify(outcome, null, 2));
}

export function validateRolloutFraction(rawRollout) {
  if (typeof rawRollout === 'boolean') {
    throw new Error(`Invalid --rollout=${rawRollout}; use --rollout=<0.01..1.0>`);
  }
  const rollout = rawRollout !== undefined ? Number(rawRollout) : 1.0;
  if (Number.isNaN(rollout) || rollout <= 0 || rollout > 1) {
    throw new Error(`Invalid --rollout=${rawRollout}; must be in (0.0, 1.0]`);
  }
  return rollout;
}

export function validateUpdatePriority(rawPriority) {
  if (rawPriority === undefined || rawPriority === null || rawPriority === '') {
    return 0;
  }
  if (typeof rawPriority === 'boolean') {
    throw new Error(`Invalid --update-priority=${rawPriority}; use --update-priority=<0..5>`);
  }
  const parsed = Number(rawPriority);
  if (!Number.isInteger(parsed) || parsed < 0 || parsed > 5) {
    throw new Error(`Invalid --update-priority=${rawPriority}; must be an integer 0..5 (0-3 Flexible, 4-5 Immediate)`);
  }
  return parsed;
}

/**
 * Pure builder for Google Play track releases (preserves active `completed` baseline during staged rollouts).
 */
export function buildTrackReleaseUpdate({
  track,
  existingReleases = [],
  versionCodes,
  rollout = 1.0,
  updatePriority = 0,
  releaseName,
  notesText,
  fallbackReleaseNotes = []
}) {
  const checkedRollout = validateRolloutFraction(rollout);
  const checkedPriority = validateUpdatePriority(updatePriority);
  const normalizedCodes = versionCodes.map(String);
  const newCodeSet = new Set(normalizedCodes);
  const preservedCompleted =
    checkedRollout < 1.0
      ? existingReleases.filter(
          (r) => r.status === 'completed' && !(r.versionCodes || []).some((vc) => newCodeSet.has(String(vc)))
        )
      : [];
  const releasePayload = {
    ...(releaseName ? { name: releaseName } : {}),
    versionCodes: normalizedCodes,
    status: checkedRollout < 1.0 ? 'inProgress' : 'completed',
    inAppUpdatePriority: checkedPriority,
    ...(checkedRollout < 1.0 ? { userFraction: checkedRollout } : {}),
    releaseNotes: notesText ? [{ language: 'en-US', text: String(notesText) }] : fallbackReleaseNotes
  };
  return {
    track,
    releases: [...preservedCompleted, releasePayload]
  };
}

/**
 * Pure builder for halting an active staged (`inProgress`) release.
 * Google Play API v3 rejects `halted` transitions on 100% `completed` releases with HTTP 400.
 */
export function buildHaltTrackUpdate({ track, existingReleases = [], versionCode }) {
  const code = String(versionCode || '');
  if (!code) {
    throw new Error('Pass --version-code=<N> to halt an active staged release');
  }
  let matched = false;
  const updatedReleases = existingReleases.map((r) => {
    if ((r.versionCodes || []).map(String).includes(code)) {
      matched = true;
      if (r.status === 'completed') {
        throw new Error(
          `Cannot API-halt versionCode ${code} on '${track}' because it is already 100% 'completed' (Google Play API v3 only halts staged 'inProgress' rollouts). Ship a forward-fix versionCode N+1, and use --rollout=0.20 on Sunday rollouts when you want instant API halt capability.`
        );
      }
      const halted = { ...r, status: 'halted' };
      delete halted.userFraction;
      return halted;
    }
    return r;
  });
  if (!matched) {
    throw new Error(`Version code ${code} not found on track '${track}'`);
  }
  return { track, releases: updatedReleases };
}

/**
 * Pure builder for expanding or completing an existing staged (`inProgress` or `halted`) release in-place.
 */
export function buildSetRolloutTrackUpdate({ track, existingReleases = [], versionCode, rollout, updatePriority }) {
  const code = String(versionCode || '');
  if (!code) {
    throw new Error('Pass --version-code=<N> for set-rollout');
  }
  if (rollout === undefined || rollout === true || String(rollout).trim() === '') {
    throw new Error('Pass explicit --rollout=<0.01..1.0> for set-rollout');
  }
  const checkedRollout = validateRolloutFraction(rollout);
  const target = existingReleases.find((r) => (r.versionCodes || []).map(String).includes(code));
  if (!target) {
    throw new Error(`Version code ${code} not found on track '${track}'`);
  }
  const existingPriority = validateUpdatePriority(target.inAppUpdatePriority ?? 0);
  if (updatePriority !== undefined) {
    const requestedPriority = validateUpdatePriority(updatePriority);
    if (requestedPriority !== existingPriority) {
      throw new Error(
        `Cannot change inAppUpdatePriority from ${existingPriority} to ${requestedPriority} on existing release ${code} (Google Play API v3 requires uploading a new release to change inAppUpdatePriority)`
      );
    }
  }
  return buildTrackReleaseUpdate({
    track,
    existingReleases,
    versionCodes: target.versionCodes,
    rollout: checkedRollout,
    updatePriority: existingPriority,
    releaseName: target.name,
    fallbackReleaseNotes: target.releaseNotes || []
  });
}

async function cmdHaltRelease(flags) {
  const track = String(flags.track || 'production');
  const versionCode = String(flags['version-code'] || '');
  const isDryRun = Boolean(flags['dry-run']);
  if (!versionCode) throw new Error('Pass --version-code=<N> to halt an active staged release');

  await enforceReviewQueueSafetyGate({
    isDryRun,
    overrideInitialReviewLock: Boolean(flags['override-initial-review-lock'])
  });

  const { accessToken } = await mintGooglePlayAccessToken();
  const outcome = await withPlayAppEdit(accessToken, { validate: true, commit: !isDryRun }, async (editId) => {
    const existingTrack = await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${track}`);
    const payload = buildHaltTrackUpdate({
      track,
      existingReleases: existingTrack.releases || [],
      versionCode
    });
    await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${track}`, {
      method: 'PUT',
      body: payload
    });
    return { mode: isDryRun ? 'DRY_RUN_HALT' : 'RELEASE_HALTED', track, versionCode, releases: payload.releases };
  });
  console.log(JSON.stringify(outcome, null, 2));
}

async function cmdSetRollout(flags) {
  const track = String(flags.track || 'production');
  const versionCode = String(flags['version-code'] || '');
  if (!versionCode || flags.rollout === undefined || flags.rollout === true || String(flags.rollout).trim() === '') {
    throw new Error('Pass --version-code=<N> and explicit --rollout=<0.01..1.0> for set-rollout');
  }
  const rollout = validateRolloutFraction(flags.rollout);
  const isDryRun = Boolean(flags['dry-run']);

  await enforceReviewQueueSafetyGate({
    isDryRun,
    overrideInitialReviewLock: Boolean(flags['override-initial-review-lock'])
  });

  const { accessToken } = await mintGooglePlayAccessToken();
  const outcome = await withPlayAppEdit(accessToken, { validate: true, commit: !isDryRun }, async (editId) => {
    const existingTrack = await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${track}`);
    const payload = buildSetRolloutTrackUpdate({
      track,
      existingReleases: existingTrack.releases || [],
      versionCode,
      rollout,
      updatePriority: flags['update-priority']
    });
    await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/${track}`, {
      method: 'PUT',
      body: payload
    });
    return {
      mode: isDryRun ? 'DRY_RUN_VALIDATED_AND_DISCARDED' : 'ROLLOUT_UPDATED',
      track,
      versionCode,
      rollout,
      releases: payload.releases
    };
  });
  console.log(JSON.stringify(outcome, null, 2));
}

export function evaluateSmokeGate({
  publicStoreLive,
  prodReleases = [],
  appDetails = null,
  expectedVersion,
  expectedVersionCode,
  expectedSha256,
  releaseApi,
  showcaseStatus = 200,
  showcaseHtml = '',
  apkRedirectStatus,
  apkRedirectLocation = '',
  apkTargetHttpOk = true,
  storeHtml = ''
}) {
  const activeReleases = prodReleases.filter((r) => r.status === 'completed' || r.status === 'inProgress');
  const activeCodes = activeReleases.flatMap((r) => (r.versionCodes || []).map(String));
  const cleanVer = expectedVersion ? expectedVersion.replace(/^v/, '') : null;
  const apiSha = typeof releaseApi?.sha256 === 'string' ? releaseApi.sha256.toLowerCase() : '';
  const hasValidShaFormat = /^[a-f0-9]{64}$/.test(apiSha);
  const shaMatchesExpected = expectedSha256 ? apiSha === expectedSha256.toLowerCase() : true;
  const showcaseHasVersion = expectedVersion ? showcaseHtml.includes(expectedVersion) : true;

  const checks = {
    playPublicHttp200: Boolean(publicStoreLive),
    playProductionTrackActive: expectedVersionCode ? activeCodes.includes(String(expectedVersionCode)) : activeCodes.length > 0,
    appSupportPhoneOmitted: appDetails ? !String(appDetails.contactPhone || '').trim() : true,
    motiskoReleaseApiVersionMatch: expectedVersion ? releaseApi?.version === expectedVersion : Boolean(releaseApi?.version),
    motiskoReleaseApiSha256Match: hasValidShaFormat && shaMatchesExpected,
    motiskoReleaseApiPlayLive: Boolean(releaseApi?.playStoreLive),
    motiskoShowcasePageOk:
      showcaseStatus === 200 &&
      showcaseHtml.includes('Get it on Google Play') &&
      showcaseHtml.includes('com.motiskoventures.gameday') &&
      showcaseHasVersion,
    motiskoApkRedirectOk:
      (apkRedirectStatus === 307 || apkRedirectStatus === 308) &&
      apkRedirectLocation.includes('releases/latest/download/MFL-GameDay-Live.apk') &&
      Boolean(apkTargetHttpOk),
    retailStorePropagatedToTargetVersion: cleanVer ? storeHtml.includes(cleanVer) : true
  };

  const hardGatesOk =
    checks.playPublicHttp200 &&
    checks.playProductionTrackActive &&
    checks.appSupportPhoneOmitted &&
    checks.motiskoReleaseApiVersionMatch &&
    checks.motiskoReleaseApiSha256Match &&
    checks.motiskoReleaseApiPlayLive &&
    checks.motiskoShowcasePageOk &&
    checks.motiskoApkRedirectOk;

  return {
    verdict: !hardGatesOk
      ? 'FAIL'
      : checks.retailStorePropagatedToTargetVersion
        ? 'PASS_ALL_LIVE'
        : 'PASS_PENDING_GOOGLE_UPDATE_SCAN',
    hardGatesOk,
    productionReleases: prodReleases.map((r) => ({
      name: r.name,
      status: r.status,
      versionCodes: r.versionCodes,
      userFraction: r.userFraction
    })),
    activeProductionVersionCodes: activeCodes,
    appDetails,
    expectedSha256: expectedSha256 || null,
    motiskoReleaseApi: releaseApi,
    checks
  };
}

async function fetchPublishedGithubReleaseSha256(expectedVersion) {
  const url = expectedVersion
    ? `https://api.github.com/repos/GinoMotisko/mfl-gameday-live/releases/tags/${expectedVersion}`
    : 'https://api.github.com/repos/GinoMotisko/mfl-gameday-live/releases/latest';
  const res = await fetch(url, {
    headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'gameday-play-publish-smoke' }
  });
  if (!res.ok) {
    throw new Error(`GitHub Release lookup failed (${res.status}) for ${url}`);
  }
  const rel = await res.json();
  const shaAsset = (rel.assets || []).find((a) => typeof a?.name === 'string' && a.name.endsWith('.apk.sha256'));
  if (!shaAsset?.browser_download_url) {
    throw new Error(`Published GitHub Release ${rel.tag_name} is missing a .apk.sha256 asset`);
  }
  const shaRes = await fetch(shaAsset.browser_download_url, {
    headers: { 'User-Agent': 'gameday-play-publish-smoke' }
  });
  if (!shaRes.ok) {
    throw new Error(`Failed to fetch .apk.sha256 asset (${shaRes.status})`);
  }
  const match = (await shaRes.text()).trim().match(/^([a-f0-9]{64})\b/i);
  if (!match) {
    throw new Error(`Malformed SHA-256 content in ${shaAsset.name}`);
  }
  return match[1].toLowerCase();
}

async function cmdSmoke(flags) {
  const expectedVersion = flags.version ? String(flags.version) : null;
  const expectedVersionCode = flags['version-code'] ? String(flags['version-code']) : null;
  const explicitSha = flags.sha256 ? String(flags.sha256).toLowerCase() : null;

  const [{ accessToken }, publicStore, releaseApiResp, showcaseResp, apkRedirectResp, storeHtmlResp, expectedSha256] =
    await Promise.all([
      mintGooglePlayAccessToken(),
      checkPublicPlayStoreLive(),
      fetch('https://www.motisko.com/api/gameday/release'),
      fetch('https://www.motisko.com/gameday'),
      fetch('https://www.motisko.com/gameday/apk', { redirect: 'manual' }),
      fetch(`${PUBLIC_STORE_URL}&hl=en_US&gl=US`),
      explicitSha ? Promise.resolve(explicitSha) : fetchPublishedGithubReleaseSha256(expectedVersion)
    ]);

  const { prodTrack, appDetails } = await withPlayAppEdit(accessToken, { commit: false }, async (editId) => {
    const [trackData, detailsData] = await Promise.all([
      playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/tracks/production`),
      playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/details`)
    ]);
    return { prodTrack: trackData, appDetails: detailsData };
  });
  const releaseApi = await releaseApiResp.json();
  const showcaseHtml = await showcaseResp.text();
  const storeHtml = await storeHtmlResp.text();
  const redirectLoc = apkRedirectResp.headers.get('location') || '';
  const apkHeadResp = redirectLoc ? await fetch(redirectLoc, { method: 'HEAD', redirect: 'follow' }) : { ok: false };

  const result = evaluateSmokeGate({
    publicStoreLive: publicStore.live,
    prodReleases: prodTrack.releases || [],
    appDetails,
    expectedVersion,
    expectedVersionCode,
    expectedSha256,
    releaseApi,
    showcaseStatus: showcaseResp.status,
    showcaseHtml,
    apkRedirectStatus: apkRedirectResp.status,
    apkRedirectLocation: redirectLoc,
    apkTargetHttpOk: apkHeadResp.ok,
    storeHtml
  });

  console.log(JSON.stringify(result, null, 2));
  if (!result.hardGatesOk) {
    process.exitCode = 1;
  }
}

function listPngsInSubdirOrRoot(rootDir, subdirName, rootFallbackRegex) {
  const subPath = path.join(rootDir, subdirName);
  if (fs.existsSync(subPath) && fs.statSync(subPath).isDirectory()) {
    return fs
      .readdirSync(subPath)
      .filter((f) => f.toLowerCase().endsWith('.png'))
      .sort()
      .map((f) => path.join(subdirName, f));
  }
  if (fs.existsSync(rootDir)) {
    return fs
      .readdirSync(rootDir)
      .filter((f) => rootFallbackRegex.test(f))
      .sort();
  }
  return [];
}

/**
 * Discovers and validates the generated `build-play-store-assets.mjs` store kit layout:
 * - `icon-512x512.png`, `feature-graphic-1024x500.png`
 * - `screenshots-phone/*.png`, `screenshots-tablet-7in/*.png`, `screenshots-tablet-10in/*.png`
 * - Plus pre-flight 24-bit RGB validation of `screenshots-foldable/*.png` (note Play API v3's
 *   `AppImageType` enum does not yet expose a dedicated foldable enum value).
 */
export function discoverStoreGraphics(dir) {
  const slotPatterns = [
    { imageType: 'icon', relFiles: ['icon-512x512.png'] },
    { imageType: 'featureGraphic', relFiles: ['feature-graphic-1024x500.png'] },
    {
      imageType: 'phoneScreenshots',
      relFiles: listPngsInSubdirOrRoot(dir, 'screenshots-phone', /^(?:\d+-)?phone-.*\.png$/i)
    },
    {
      imageType: 'sevenInchScreenshots',
      relFiles: listPngsInSubdirOrRoot(dir, 'screenshots-tablet-7in', /^(?:\d+-)?tab(?:let)?7-.*\.png$/i)
    },
    {
      imageType: 'tenInchScreenshots',
      relFiles: listPngsInSubdirOrRoot(dir, 'screenshots-tablet-10in', /^(?:\d+-)?tab(?:let)?10-.*\.png$/i)
    }
  ];

  const verifiedUploads = [];
  for (const slot of slotPatterns) {
    for (const relFile of slot.relFiles) {
      const fullPath = path.join(dir, relFile);
      if (fs.existsSync(fullPath)) {
        const buf = fs.readFileSync(fullPath);
        const dims = verifyPng24BitRGBOrIcon(buf, relFile, slot.imageType);
        verifiedUploads.push({ imageType: slot.imageType, file: relFile, fullPath, buf, dims });
      }
    }
  }

  // Also pre-flight validate any generated foldable screenshots for 24-bit RGB compliance
  const foldableRelFiles = listPngsInSubdirOrRoot(dir, 'screenshots-foldable', /^(?:\d+-)?fold(?:able)?-.*\.png$/i);
  let verifiedFoldablesCount = 0;
  for (const relFile of foldableRelFiles) {
    const fullPath = path.join(dir, relFile);
    if (fs.existsSync(fullPath)) {
      verifyPng24BitRgbBuffer(fs.readFileSync(fullPath), relFile);
      verifiedFoldablesCount++;
    }
  }

  return { verifiedUploads, verifiedFoldablesCount };
}

async function cmdSyncGraphics(flags) {
  const dir = path.resolve(
    flags.dir || 'C:/Users/motis/OneDrive/Motisko Ventures LLC/Google-Play-Console-Kit/2-App-Bundle-And-Store-Graphics'
  );
  const lang = String(flags.lang || 'en-US');
  const isDryRun = Boolean(flags['dry-run']);

  const { verifiedUploads, verifiedFoldablesCount } = discoverStoreGraphics(dir);
  if (verifiedUploads.length === 0) {
    throw new Error(`No matching graphics found in ${dir}`);
  }
  console.log(
    `[preflight] Verified ${verifiedUploads.length} API-syncable graphics (+ ${verifiedFoldablesCount} 24-bit RGB foldable screenshots) in ${dir}`
  );

  await enforceReviewQueueSafetyGate({
    isDryRun,
    overrideInitialReviewLock: Boolean(flags['override-initial-review-lock'])
  });

  const { accessToken } = await mintGooglePlayAccessToken();
  const outcome = await withPlayAppEdit(accessToken, { validate: true, commit: !isDryRun }, async (editId) => {
    const byType = new Map();
    for (const item of verifiedUploads) {
      if (!byType.has(item.imageType)) byType.set(item.imageType, []);
      byType.get(item.imageType).push(item);
    }
    const uploadedCounts = {};
    for (const [imageType, items] of byType.entries()) {
      await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/listings/${lang}/${imageType}`, {
        method: 'DELETE'
      });
      uploadedCounts[imageType] = 0;
      for (const item of items) {
        await playApiFetch(
          accessToken,
          `${ANDROID_PUBLISHER_UPLOAD}/edits/${editId}/listings/${lang}/${imageType}?uploadType=media`,
          { method: 'POST', body: item.buf, contentType: 'image/png' }
        );
        uploadedCounts[imageType]++;
      }
    }
    return {
      mode: isDryRun ? 'DRY_RUN_VALIDATED_AND_DISCARDED' : 'COMMITTED_GRAPHICS',
      uploadedCounts,
      verifiedFoldablesUiOnlyCount: verifiedFoldablesCount
    };
  });

  console.log(JSON.stringify(outcome, null, 2));
}

function verifyPng24BitRGBOrIcon(buf, file, imageType) {
  // Feature graphic & all screenshots MUST be 24-bit RGB (colorType === 2); 512x512 icon allows RGB or RGBA
  if (imageType === 'icon') {
    const pngSig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
    if (buf.length < 33 || !buf.subarray(0, 8).equals(pngSig)) throw new Error(`${file}: Invalid PNG`);
    return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20), colorType: buf.readUInt8(25) };
  }
  return verifyPng24BitRgbBuffer(buf, file);
}

async function cmdSyncListing(flags) {
  const lang = String(flags.lang || 'en-US');
  const isDryRun = Boolean(flags['dry-run']);
  const title = flags.title ? String(flags.title) : undefined;
  const shortDescription = flags.short ? String(flags.short) : undefined;
  const fullDescription = flags['full-file'] ? fs.readFileSync(path.resolve(flags['full-file']), 'utf8').trim() : undefined;

  if (title && title.length > 30) throw new Error(`Play Store title exceeds 30 chars (${title.length})`);
  if (shortDescription && shortDescription.length > 80) {
    throw new Error(`Play Store shortDescription exceeds 80 chars (${shortDescription.length})`);
  }
  if (fullDescription && fullDescription.length > 4000) {
    throw new Error(`Play Store fullDescription exceeds 4000 chars (${fullDescription.length})`);
  }

  await enforceReviewQueueSafetyGate({
    isDryRun,
    overrideInitialReviewLock: Boolean(flags['override-initial-review-lock'])
  });

  const { accessToken } = await mintGooglePlayAccessToken();
  const outcome = await withPlayAppEdit(accessToken, { validate: true, commit: !isDryRun }, async (editId) => {
    const existing = await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/listings/${lang}`);
    const updated = {
      language: lang,
      title: title ?? existing.title,
      shortDescription: shortDescription ?? existing.shortDescription,
      fullDescription: fullDescription ?? existing.fullDescription,
      video: '' // Explicitly keep blank per AGENTS.md Section 6.1
    };
    await playApiFetch(accessToken, `${ANDROID_PUBLISHER_BASE}/edits/${editId}/listings/${lang}`, {
      method: 'PUT',
      body: updated
    });
    return { mode: isDryRun ? 'DRY_RUN_VALIDATED_AND_DISCARDED' : 'COMMITTED_LISTING', title: updated.title };
  });
  console.log(JSON.stringify(outcome, null, 2));
}

async function main() {
  const { command, flags } = parseArgs(process.argv.slice(2));
  switch (command) {
    case 'status':
      await cmdStatus();
      break;
    case 'telemetry':
      await cmdTelemetry(flags);
      break;
    case 'vitals':
      await cmdVitals();
      break;
    case 'reviews':
      await cmdReviews();
      break;
    case 'validate-bundle': {
      const aab = path.resolve(flags.aab || 'app/build/outputs/bundle/playStoreRelease/app-playStore-release.aab');
      console.log(JSON.stringify(verifyAabBundleIntegrity(aab), null, 2));
      break;
    }
    case 'upload-internal':
    case 'upload-release':
      await cmdUploadInternal(flags);
      break;
    case 'promote':
      await cmdPromote(flags);
      break;
    case 'halt-release':
      await cmdHaltRelease(flags);
      break;
    case 'set-rollout':
      await cmdSetRollout(flags);
      break;
    case 'smoke':
      await cmdSmoke(flags);
      break;
    case 'sync-graphics':
      await cmdSyncGraphics(flags);
      break;
    case 'sync-listing':
      await cmdSyncListing(flags);
      break;
    case 'stage-release': {
      const { runStageReleaseCli } = await import('./stage-release.mjs');
      try {
        console.log(JSON.stringify(runStageReleaseCli(flags, process.env), null, 2));
      } catch (err) {
        err.exitCode = 2;
        throw err;
      }
      break;
    }
    default:
      console.log(`Usage: node scripts/play-publish.mjs <command> [flags]
Commands:
  status                                    Read-only Play Console track & listing status (0 mutations)
  telemetry [--days=30] [--ga-property=ID]  Unified Play Vitals + Crashlytics + GA4 + GitHub download audit
  smoke [--version=vX.Y.Z] [--version-code] Post-release 4-gate smoke regression across Play + motisko.com
  vitals                                    Read-only Android Vitals crash & ANR rate sets
  reviews                                   Read-only Google Play user reviews
  validate-bundle [--aab=<path>]            Offline SHA-256 cert + embedded R8 mapping check
  upload-release [--track=production] ...   Upload signed .aab to target track (--rollout, --dry-run)
  promote --from=internal --to=production   Promote track (--rollout=0.20, --dry-run supported)
  set-rollout --track=production --version-code=<N> --rollout=1.0  Expand or complete a staged rollout
  halt-release --track=production --version-code=<N>  Emergency halt for staged ('inProgress') rollout
  sync-graphics [--dir=<path>]              Validate 24-bit RGB PNGs & sync store graphics (--dry-run)
  sync-listing [--title] [--short] [--full-file]  Sync en-US store copy (--dry-run)
  stage-release [--out-dir=<path>] [--keep=2]     Stage signed binaries outside OneDrive (keep-latest-2)`);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((err) => {
    console.error(`[play-publish ERROR] ${err.message}`);
    process.exitCode = Number.isInteger(err.exitCode) ? err.exitCode : 1;
  });
}
