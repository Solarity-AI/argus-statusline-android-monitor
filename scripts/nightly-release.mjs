#!/usr/bin/env node
// Nightly release rule (owner order 2026-12-20): at 00:00 Dallas time, release main when it
// has commits since the last release tag; at most 1 release per Dallas calendar day.
//   node scripts/nightly-release.mjs decide   -> release=, tag=, code=, reason= lines
import {execFileSync} from 'node:child_process';
import {mkdtempSync, readFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

const ZONE = 'America/Chicago';
const TAG_RE = /^v(\d+)\.(\d+)\.(\d+)$/;

export function dallasParts(date) {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: ZONE, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', hourCycle: 'h23',
  }).formatToParts(date);
  const get = type => parts.find(p => p.type === type).value;
  return {day: `${get('year')}-${get('month')}-${get('day')}`, hour: Number(get('hour'))};
}

const parse = v => { const m = TAG_RE.exec(v); if (!m) throw new Error(`${v} is not v1.2.3`); return m.slice(1).map(Number); };
const cmp = (a, b) => a[0] - b[0] || a[1] - b[1] || a[2] - b[2];

/**
 * Next version and versionCode. gradleName/gradleCode come from app/build.gradle.kts on main.
 * A versionName on main newer than the last tag ships as is; otherwise the patch goes up by 1
 * and versionCode rises by the same number of steps from the one on main.
 * Nightlies never write their code back to main, so the code is also kept above [lastCode],
 * the versionCode of the last shipped APK: Android refuses an update with a lower one (issue #11).
 */
export function nextVersion(lastTag, gradleName, gradleCode, lastCode = 0) {
  const last = parse(lastTag);
  const g = parse(`v${gradleName}`);
  const above = code => Math.max(code, lastCode + 1);
  if (cmp(g, last) > 0) return {tag: `v${gradleName}`, code: above(gradleCode)};
  const next = [last[0], last[1], last[2] + 1];
  const steps = g[0] === next[0] && g[1] === next[1] ? next[2] - g[2] : 1;
  return {tag: `v${next.join('.')}`, code: above(gradleCode + Math.max(1, steps))};
}

/** versionCode from `aapt2 dump badging <apk>` output. */
export function apkVersionCode(badging) {
  const m = /^package: .*\bversionCode='(\d+)'/m.exec(badging);
  if (!m) throw new Error('no versionCode in the aapt2 badging output');
  return Number(m[1]);
}

/** versionCode of StatusLine.apk attached to [tag], read with aapt2 from the runner's Android SDK. */
function shippedCode(sh, repo, tag) {
  const dir = mkdtempSync(join(tmpdir(), 'nightly-'));
  try {
    sh('gh', ['release', 'download', tag, '--repo', repo, '--pattern', 'StatusLine.apk', '--dir', dir]);
    const aapt2 = join(process.env.ANDROID_HOME ?? '', 'build-tools', '36.0.0', 'aapt2');
    return apkVersionCode(sh(aapt2, ['dump', 'badging', join(dir, 'StatusLine.apk')]));
  } finally {
    rmSync(dir, {recursive: true, force: true});
  }
}

/**
 * Last release tag and publish times from the GitHub releases API (issue #10).
 * A release's created_at is the date of its tagged commit, so a nightly that tags yesterday's
 * HEAD at 00:00 would count for yesterday; published_at is when it really shipped. Drafts never
 * shipped. The last tag is the highest version, never the API's order (sorted by created_at).
 */
export function releaseFacts(releases) {
  const shipped = releases.filter(r => !r.draft && r.published_at && TAG_RE.test(r.tag_name));
  if (!shipped.length) throw new Error('no earlier release tag found');
  const lastTag = shipped.map(r => r.tag_name).reduce((a, b) => (cmp(parse(b), parse(a)) > 0 ? b : a));
  return {lastTag, releaseTimes: shipped.map(r => r.published_at)};
}

/** releaseTimes are publish times (see releaseFacts). */
export function decide({now, lastTag, commitsSinceLast, releaseTimes, manual = false}) {
  const {day, hour} = dallasParts(now);
  // 2 UTC crons (05:00, 06:00) cover 00:00 Dallas in summer and winter time.
  if (!manual && hour > 2) return {release: false, reason: `Dallas hour is ${hour}, not the 00:00 window`};
  if (releaseTimes.some(t => dallasParts(new Date(t)).day === day)) {
    return {release: false, reason: `a release already exists for Dallas day ${day}`};
  }
  if (commitsSinceLast < 1) return {release: false, reason: `main has no commits since ${lastTag}`};
  return {release: true, reason: `${commitsSinceLast} commit(s) on main since ${lastTag}`};
}

function main() {
  const sh = (c, a) => execFileSync(c, a, {encoding: 'utf8'}).trim();
  const repo = process.env.GITHUB_REPOSITORY;
  const {lastTag, releaseTimes} = releaseFacts(JSON.parse(sh('gh', ['api', `repos/${repo}/releases?per_page=30`, '--jq',
    '[.[] | {tag_name, created_at, published_at, draft}]'])));
  const commitsSinceLast = Number(sh('git', ['rev-list', '--count', `${lastTag}..HEAD`]));
  const r = decide({now: new Date(), lastTag, commitsSinceLast, releaseTimes, manual: process.env.NIGHTLY_MANUAL === 'true'});
  const gradle = readFileSync('app/build.gradle.kts', 'utf8');
  const name = /versionName = "([^"]+)"/.exec(gradle)[1];
  const code = Number(/versionCode = (\d+)/.exec(gradle)[1]);
  const v = r.release ? nextVersion(lastTag, name, code, shippedCode(sh, repo, lastTag)) : {tag: '', code: ''};
  console.log(`release=${r.release}\ntag=${v.tag}\ncode=${v.code}\nreason=${r.reason}`);
}

/** A tag push builds with the code on main: stop it when that code is not above the last release's (#11). */
function checkCode(apk, tag) {
  const sh = (c, a) => execFileSync(c, a, {encoding: 'utf8'}).trim();
  const repo = process.env.GITHUB_REPOSITORY;
  const others = JSON.parse(sh('gh', ['api', `repos/${repo}/releases?per_page=30`, '--jq',
    '[.[] | {tag_name, created_at, published_at, draft}]'])).filter(r => r.tag_name !== tag);
  const {lastTag} = releaseFacts(others);
  const lastCode = shippedCode(sh, repo, lastTag);
  const aapt2 = join(process.env.ANDROID_HOME ?? '', 'build-tools', '36.0.0', 'aapt2');
  const built = apkVersionCode(sh(aapt2, ['dump', 'badging', apk]));
  if (built <= lastCode) {
    throw new Error(`versionCode ${built} is not above ${lastCode} of ${lastTag}: Android would refuse the update. Raise versionCode in app/build.gradle.kts.`);
  }
  console.log(`versionCode ${built} is above ${lastCode} of ${lastTag}`);
}

if (process.argv[2] === 'decide') main();
if (process.argv[2] === 'check-code') checkCode(process.argv[3], process.argv[4]);
