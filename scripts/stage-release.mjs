#!/usr/bin/env node
/**
 * scripts/stage-release.mjs
 *
 * Dedicated Local (Non-OneDrive) Release Binary Staging & Keep-Latest-2 Rotation
 * for MFL GameDay Live (`com.motiskoventures.gameday` + `com.mflgameday.live`).
 *
 * Enforces:
 * 1. Fatal OneDrive Binary-Block Guardrail (`assertNonOneDriveBinaryTarget`):
 *    Aborts with exit code 2 and writes 0 bytes if any `.aab`, `.apk`, `.sha256`, `.zip`,
 *    `mapping-*.txt`, or staging directory resolves inside `$env:OneDrive`,
 *    `$env:OneDriveConsumer`, `$env:OneDriveCommercial`, or any `*\OneDrive*` path
 *    (including symlink/junction realpath traversal).
 * 2. Cryptographic Signing & R8 Mapping Verification:
 *    Verifies Play Store `.aab` and Direct `.apk` signing certificate SHA-256
 *    (`4FFDDDA61399A4B04CF9A530AD68727F702D6DBBF6754107500265A7E2E350EB`) and embedded
 *    `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map`.
 * 3. Automatic Keep-Latest-2 Rotation (`pruneStagedReleaseVersions`):
 *    Retains strictly the latest `keep` (default `2`) semantic versions in
 *    `~/.gemini/antigravity/releases/mfl-gameday-live` (`C:\Users\motis\.gemini\antigravity\releases\mfl-gameday-live`).
 */

import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { EXPECTED_CERT_SHA256, parseArgs, verifyAabStructure } from './play-publish.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..');

export const DEFAULT_RELEASE_STAGE_DIR = path.join(
  os.homedir(),
  '.gemini',
  'antigravity',
  'releases',
  'mfl-gameday-live'
);

const BLOCKED_BINARY_ARTIFACT_RE = /\.(?:aab|apk|zip|sha256|so|sym)$/i;
const BLOCKED_MAPPING_FILE_RE = /^mapping[-_.].*\.txt$/i;

function normalizeForComparison(p) {
  const resolved = path.resolve(p);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

function resolveRealAncestorPath(targetPath, depth = 0) {
  if (depth > 32) {
    throw new Error(`[FATAL ONEDRIVE BLOCK] Excessive symlink indirection (>32) resolving "${targetPath}"`);
  }
  const abs = path.resolve(targetPath);
  const trailingSegments = [];
  let cursor = abs;
  while (true) {
    const st = fs.lstatSync(cursor, { throwIfNoEntry: false });
    if (st) {
      if (st.isSymbolicLink()) {
        const linkRaw = fs.readlinkSync(cursor);
        const linkAbs = path.resolve(path.dirname(cursor), linkRaw);
        return resolveRealAncestorPath(path.join(linkAbs, ...trailingSegments), depth + 1);
      }
      const realBase = fs.realpathSync(cursor);
      return path.join(realBase, ...trailingSegments);
    }
    const parent = path.dirname(cursor);
    if (parent === cursor) {
      return path.join(cursor, ...trailingSegments);
    }
    trailingSegments.unshift(path.basename(cursor));
    cursor = parent;
  }
}

function isInsideDir(candidateNorm, rootDirRaw) {
  if (!rootDirRaw || !String(rootDirRaw).trim()) return false;
  const rootNorm = normalizeForComparison(String(rootDirRaw).trim()).replace(/[\\/]+$/, '');
  return candidateNorm === rootNorm || candidateNorm.startsWith(`${rootNorm}${path.sep}`);
}

/**
 * Throws a fatal Error before any mkdir/write if `targetPath` or its resolved realpath
 * points inside OneDrive (`$env:OneDrive`, `$env:OneDriveConsumer`, `$env:OneDriveCommercial`,
 * or any `*\OneDrive*` directory segment).
 */
export function assertNonOneDriveBinaryTarget(targetPath, env = process.env) {
  if (!targetPath || !String(targetPath).trim()) {
    throw new Error('[FATAL ONEDRIVE BLOCK] Staging target path must not be empty.');
  }

  const rawResolved = path.resolve(String(targetPath));
  const realResolved = resolveRealAncestorPath(rawResolved);
  const candidates = [rawResolved, realResolved];

  const envRoots = [env.OneDrive, env.ONEDRIVE, env.OneDriveConsumer, env.ONEDRIVECONSUMER, env.OneDriveCommercial, env.ONEDRIVECOMMERCIAL].filter(
    Boolean
  );
  const realEnvRoots = envRoots.map((r) => {
    try {
      return fs.existsSync(r) ? fs.realpathSync(r) : path.resolve(r);
    } catch {
      return path.resolve(r);
    }
  });

  for (const candidate of candidates) {
    const norm = normalizeForComparison(candidate);
    for (const root of [...envRoots, ...realEnvRoots]) {
      if (isInsideDir(norm, root)) {
        throw new Error(
          `[FATAL ONEDRIVE BLOCK] Refusing to stage or write release binary/mapping output "${targetPath}" inside OneDrive ("${root}"). ` +
            `Stage heavy build artifacts exclusively to "${DEFAULT_RELEASE_STAGE_DIR}".`
        );
      }
    }
    if (/(?:^|[\\/])onedrive[^\\/]*(?:[\\/]|$)/i.test(candidate)) {
      throw new Error(
        `[FATAL ONEDRIVE BLOCK] Refusing to stage or write release binary/mapping output "${targetPath}" into a OneDrive path ("${candidate}"). ` +
          `Stage heavy build artifacts exclusively to "${DEFAULT_RELEASE_STAGE_DIR}".`
      );
    }
  }

  return realResolved;
}

export function isBinaryOrMappingArtifactName(fileName) {
  const base = path.basename(fileName);
  return BLOCKED_BINARY_ARTIFACT_RE.test(base) || BLOCKED_MAPPING_FILE_RE.test(base);
}

function resolveKeytoolBin() {
  const candidates = [];
  if (process.env.JAVA_HOME) {
    candidates.push(path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'keytool.exe' : 'keytool'));
  }
  if (process.env.LOCALAPPDATA) {
    candidates.push(path.join(process.env.LOCALAPPDATA, 'Android', 'jdk', 'jdk-21.0.13.1+2', 'bin', 'keytool.exe'));
  }
  candidates.push('C:/Program Files/Android/Android Studio/jbr/bin/keytool.exe');
  candidates.push('keytool');
  return candidates.find((c) => c === 'keytool' || fs.existsSync(c)) || 'keytool';
}

export function verifyJarSigningCertSha256(artifactPath, expectedSha256 = EXPECTED_CERT_SHA256) {
  if (!fs.existsSync(artifactPath)) {
    throw new Error(`Signed artifact not found: ${artifactPath}`);
  }
  const keytoolBin = resolveKeytoolBin();
  const certOut = execFileSync(keytoolBin, ['-printcert', '-jarfile', artifactPath], {
    encoding: 'utf8',
    timeout: 30000
  });
  const shaMatch = certOut.match(/SHA256:\s*([0-9A-F:]{95})/i);
  if (!shaMatch) {
    throw new Error(`Artifact appears unsigned or missing V1/JAR SHA-256 certificate in keytool output: ${artifactPath}`);
  }
  const actualSha = shaMatch[1].replace(/:/g, '').toUpperCase();
  if (actualSha !== expectedSha256.toUpperCase()) {
    throw new Error(
      `Signing certificate SHA-256 mismatch on ${artifactPath}!\n  Expected: ${expectedSha256.toUpperCase()}\n  Actual:   ${actualSha}`
    );
  }
  return actualSha;
}

export function parseSemverTuple(verStr) {
  const clean = String(verStr).trim().replace(/^v/i, '');
  const m = clean.match(/^(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$/);
  if (!m) return null;
  return [Number(m[1]), Number(m[2]), Number(m[3])];
}

export function compareSemverDesc(a, b) {
  const ta = parseSemverTuple(a);
  const tb = parseSemverTuple(b);
  if (!ta && !tb) return String(b).localeCompare(String(a));
  if (!ta) return 1;
  if (!tb) return -1;
  for (let i = 0; i < 3; i++) {
    if (ta[i] !== tb[i]) return tb[i] - ta[i];
  }
  return 0;
}

const VERSIONED_STAGE_PATTERNS = [
  /^GameDay-Live-PlayStore-v(\d+\.\d+\.\d+)\.aab$/i,
  /^mapping-playStoreRelease-v(\d+\.\d+\.\d+)\.txt$/i,
  /^MFL-GameDay-Live-v(\d+\.\d+\.\d+)\.apk$/i,
  /^MFL-GameDay-Live-v(\d+\.\d+\.\d+)\.apk\.sha256$/i
];

export function extractStagedArtifactVersion(fileName) {
  for (const re of VERSIONED_STAGE_PATTERNS) {
    const m = fileName.match(re);
    if (m) return m[1];
  }
  return null;
}

/**
 * Prunes versioned release artifacts in `stageDir` so only the newest `keepCount` (default 2)
 * semantic versions remain on disk.
 */
export function pruneStagedReleaseVersions(stageDir, keepCount = 2, env = process.env) {
  assertNonOneDriveBinaryTarget(stageDir, env);
  const keep = Number(keepCount);
  if (!Number.isInteger(keep) || keep < 1) {
    throw new Error(`Invalid keepCount=${keepCount}; expected integer >= 1`);
  }
  if (!fs.existsSync(stageDir)) {
    return { keptVersions: [], prunedFiles: [] };
  }

  const entries = fs.readdirSync(stageDir);
  const versionMap = new Map();
  for (const name of entries) {
    const ver = extractStagedArtifactVersion(name);
    if (!ver) continue;
    if (!versionMap.has(ver)) versionMap.set(ver, []);
    versionMap.get(ver).push(name);
  }

  const sortedVersions = [...versionMap.keys()].sort(compareSemverDesc);
  const keptVersions = sortedVersions.slice(0, keep);
  const prunedVersions = sortedVersions.slice(keep);
  const prunedFiles = [];

  for (const oldVer of prunedVersions) {
    for (const fileName of versionMap.get(oldVer)) {
      const fullPath = path.join(stageDir, fileName);
      if (fs.existsSync(fullPath)) {
        fs.unlinkSync(fullPath);
        prunedFiles.push(fileName);
      }
    }
  }

  return { keptVersions, prunedFiles };
}

function readGradleVersionInfo(repoRoot = REPO_ROOT) {
  const gradleText = fs.readFileSync(path.join(repoRoot, 'app', 'build.gradle.kts'), 'utf8');
  const vcMatch = gradleText.match(/\bversionCode\s*=\s*(\d+)/);
  const vnMatch = gradleText.match(/\bversionName\s*=\s*"([^"]+)"/);
  if (!vcMatch || !vnMatch) {
    throw new Error('Could not parse versionCode / versionName from app/build.gradle.kts');
  }
  return { versionCode: Number(vcMatch[1]), versionName: vnMatch[1] };
}

function sha256File(filePath) {
  return crypto.createHash('sha256').update(fs.readFileSync(filePath)).digest('hex');
}

export function stageReleaseArtifacts({
  outDir = DEFAULT_RELEASE_STAGE_DIR,
  keepCount = 2,
  version,
  aabPath = path.join(REPO_ROOT, 'app/build/outputs/bundle/playStoreRelease/app-playStore-release.aab'),
  mappingPath = path.join(REPO_ROOT, 'app/build/outputs/mapping/playStoreRelease/mapping.txt'),
  apkPath = path.join(REPO_ROOT, 'app/build/outputs/apk/direct/release/app-direct-release.apk'),
  skipCertCheck = false,
  env = process.env
} = {}) {
  // Gate 1 & Gate 2: Fatal check BEFORE creating directories or writing a single byte
  const safeOutDir = assertNonOneDriveBinaryTarget(outDir, env);

  const gradleVer = readGradleVersionInfo(REPO_ROOT);
  const cleanVersion = (version ? String(version).replace(/^v/i, '') : gradleVer.versionName).trim();
  if (!parseSemverTuple(cleanVersion)) {
    throw new Error(`Invalid release semantic version "${cleanVersion}"`);
  }

  const aabStruct = verifyAabStructure(aabPath);
  let aabCertSha256 = null;
  let apkCertSha256 = null;
  if (!skipCertCheck) {
    aabCertSha256 = verifyJarSigningCertSha256(aabPath, EXPECTED_CERT_SHA256);
  }

  if (!fs.existsSync(mappingPath) || fs.statSync(mappingPath).size < 1000) {
    throw new Error(`Missing or empty R8 mapping file: ${mappingPath}`);
  }

  const hasDirectApk = fs.existsSync(apkPath);
  if (hasDirectApk && !skipCertCheck) {
    apkCertSha256 = verifyJarSigningCertSha256(apkPath, EXPECTED_CERT_SHA256);
  }

  const destAab = path.join(safeOutDir, `GameDay-Live-PlayStore-v${cleanVersion}.aab`);
  const destMapping = path.join(safeOutDir, `mapping-playStoreRelease-v${cleanVersion}.txt`);
  assertNonOneDriveBinaryTarget(destAab, env);
  assertNonOneDriveBinaryTarget(destMapping, env);

  fs.mkdirSync(safeOutDir, { recursive: true });
  fs.copyFileSync(aabPath, destAab);
  fs.copyFileSync(mappingPath, destMapping);

  const stagedFiles = [
    { file: path.basename(destAab), bytes: fs.statSync(destAab).size, sha256: sha256File(destAab) },
    { file: path.basename(destMapping), bytes: fs.statSync(destMapping).size, sha256: sha256File(destMapping) }
  ];

  if (hasDirectApk) {
    const destVersionedApk = path.join(safeOutDir, `MFL-GameDay-Live-v${cleanVersion}.apk`);
    const destLatestApk = path.join(safeOutDir, 'MFL-GameDay-Live.apk');
    const destShaFile = path.join(safeOutDir, `MFL-GameDay-Live-v${cleanVersion}.apk.sha256`);
    assertNonOneDriveBinaryTarget(destVersionedApk, env);
    assertNonOneDriveBinaryTarget(destLatestApk, env);
    assertNonOneDriveBinaryTarget(destShaFile, env);

    fs.copyFileSync(apkPath, destVersionedApk);
    fs.copyFileSync(apkPath, destLatestApk);
    const apkSha = sha256File(destVersionedApk);
    fs.writeFileSync(destShaFile, `${apkSha}  MFL-GameDay-Live.apk\n`, 'utf8');

    stagedFiles.push(
      { file: path.basename(destVersionedApk), bytes: fs.statSync(destVersionedApk).size, sha256: apkSha },
      { file: path.basename(destLatestApk), bytes: fs.statSync(destLatestApk).size, sha256: apkSha },
      { file: path.basename(destShaFile), bytes: fs.statSync(destShaFile).size, sha256: sha256File(destShaFile) }
    );
  }

  const rotation = pruneStagedReleaseVersions(safeOutDir, keepCount, env);

  return {
    stageDir: safeOutDir,
    version: `v${cleanVersion}`,
    versionCode: gradleVer.versionCode,
    aabCertSha256,
    apkCertSha256,
    hasEmbeddedProguardMap: aabStruct.hasEmbeddedProguardMap,
    hasNativeDebugSymbols: aabStruct.hasNativeDebugSymbols,
    keepCount: Number(keepCount),
    keptVersions: rotation.keptVersions.map((v) => `v${v}`),
    prunedFiles: rotation.prunedFiles,
    stagedFiles
  };
}

export function runStageReleaseCli(flags, env = process.env) {
  // Explicit target write/guardrail check mode (e.g., --target="$env:OneDrive\__block_test\mapping-test.txt")
  if (flags.target) {
    const targetPath = String(flags.target);
    const resolvedTarget = assertNonOneDriveBinaryTarget(targetPath, env);
    if (flags['check-only']) {
      return { ok: true, checkedTarget: resolvedTarget };
    }
    const outDir = isBinaryOrMappingArtifactName(targetPath) ? path.dirname(targetPath) : targetPath;
    return stageReleaseArtifacts({
      outDir,
      keepCount: flags.keep ? Number(flags.keep) : 2,
      version: flags.version,
      aabPath: flags.aab ? path.resolve(String(flags.aab)) : undefined,
      mappingPath: flags.mapping ? path.resolve(String(flags.mapping)) : undefined,
      apkPath: flags.apk ? path.resolve(String(flags.apk)) : undefined,
      env
    });
  }

  return stageReleaseArtifacts({
    outDir: flags['out-dir'] ? String(flags['out-dir']) : DEFAULT_RELEASE_STAGE_DIR,
    keepCount: flags.keep ? Number(flags.keep) : 2,
    version: flags.version,
    aabPath: flags.aab ? path.resolve(String(flags.aab)) : undefined,
    mappingPath: flags.mapping ? path.resolve(String(flags.mapping)) : undefined,
    apkPath: flags.apk ? path.resolve(String(flags.apk)) : undefined,
    env
  });
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const { flags } = parseArgs(process.argv.slice(2));
    console.log(JSON.stringify(runStageReleaseCli(flags, process.env), null, 2));
  } catch (err) {
    console.error(err.message);
    process.exit(2);
  }
}
