import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {apkVersionCode, dallasParts, decide, nextVersion, releaseFacts} from './nightly-release.mjs';

const base = {lastTag: 'v1.2.2', commitsSinceLast: 1, releaseTimes: []};

test('Dallas midnight in winter and summer time', () => {
  assert.deepEqual(dallasParts(new Date('2026-12-21T06:00:00Z')), {day: '2026-12-21', hour: 0});
  assert.equal(dallasParts(new Date('2026-07-15T05:00:00Z')).hour, 0);
});
test('skips the cron that lands on 23:00 Dallas', () => {
  assert.equal(decide({...base, now: new Date('2026-12-21T05:00:00Z')}).release, false);
});
test('releases when main changed since the last tag', () => {
  assert.equal(decide({...base, now: new Date('2026-12-21T06:00:00Z')}).release, true);
});
test('skips when main has no commits since the last tag', () => {
  assert.equal(decide({...base, commitsSinceLast: 0, now: new Date('2026-12-21T06:00:00Z')}).release, false);
});
test('at most 1 release per Dallas day', () => {
  const r = decide({...base, now: new Date('2026-07-15T06:00:00Z'), releaseTimes: ['2026-07-15T05:03:00Z']});
  assert.equal(r.release, false);
  assert.match(r.reason, /already exists for Dallas day 2026-07-15/);
  assert.equal(decide({...base, now: new Date('2026-12-21T06:00:00Z'), releaseTimes: ['2026-12-21T03:13:00Z']}).release, true);
});
test('next version raises the patch and versionCode', () => {
  assert.deepEqual(nextVersion('v1.2.2', '1.2.2', 6), {tag: 'v1.2.3', code: 7});
  assert.deepEqual(nextVersion('v1.2.4', '1.2.2', 6), {tag: 'v1.2.5', code: 9});
  assert.deepEqual(nextVersion('v1.2.2', '1.3.0', 10), {tag: 'v1.3.0', code: 10});
});
// Issue #10: GitHub's created_at is the tagged commit's date; the nightly tags yesterday's HEAD.
const nightly = {tag_name: 'v1.2.3', draft: false, created_at: '2026-12-21T02:00:00Z', published_at: '2026-12-21T06:04:00Z'};
const older = {tag_name: 'v1.2.2', draft: false, created_at: '2026-12-20T03:10:50Z', published_at: '2026-12-20T03:13:14Z'};
test('a release published after midnight counts for that Dallas day, whatever its commit date', () => {
  const {lastTag, releaseTimes} = releaseFacts([nightly, older]);
  for (const now of ['2026-12-21T07:00:00Z', '2026-12-21T20:00:00Z']) {
    const r = decide({lastTag, commitsSinceLast: 1, releaseTimes, now: new Date(now), manual: true});
    assert.equal(r.release, false, now);
    assert.match(r.reason, /already exists for Dallas day 2026-12-21/);
  }
});
test('the last tag is the highest version; drafts and other tags never count', () => {
  const draft = {tag_name: 'v1.2.9', draft: true, created_at: '2026-12-22T01:00:00Z', published_at: null};
  const rc = {tag_name: 'v1.3.0-rc.1', draft: false, created_at: '2026-12-22T01:00:00Z', published_at: '2026-12-22T01:00:00Z'};
  const f = releaseFacts([draft, rc, older, nightly]);
  assert.equal(f.lastTag, 'v1.2.3');
  assert.deepEqual(f.releaseTimes, [older.published_at, nightly.published_at]);
  assert.throws(() => releaseFacts([draft]), /no earlier release tag/);
});
// Issue #11: Android refuses an update whose versionCode is lower than the installed one.
test('versionCode always rises above the last shipped APK, even after a version bump on main', () => {
  // Nightlies from main at 1.2.2 (code 6) ship v1.2.3 = 7, v1.2.4 = 8, v1.2.5 = 9; main never learns those codes.
  assert.deepEqual(nextVersion('v1.2.4', '1.2.2', 6, 8), {tag: 'v1.2.5', code: 9});
  // Then main is bumped by hand to 1.2.6 / 7 or 1.3.0 / 7: the next release must still be above 9.
  assert.deepEqual(nextVersion('v1.2.5', '1.2.6', 7, 9), {tag: 'v1.2.6', code: 10});
  assert.deepEqual(nextVersion('v1.2.5', '1.3.0', 7, 9), {tag: 'v1.3.0', code: 10});
  assert.deepEqual(nextVersion('v1.2.5', '1.2.2', 6, 9), {tag: 'v1.2.6', code: 10});
});
test('reads versionCode from aapt2 badging output', () => {
  assert.equal(apkVersionCode("package: name='ai.solarity.statusline' versionCode='9' versionName='1.2.5' platformBuildVersionName='16'"), 9);
  assert.throws(() => apkVersionCode('ERROR: dump failed'), /no versionCode/);
});

// The keeper runs on the computer, so it has no test in the app. keep-helper.test.sh needs no phone and no adb.
test('the keeper asks for reports, alarms and leaves a switched-off phone alone', () => {
  const r = spawnSync('bash', ['scripts/keep-helper.test.sh'], {encoding: 'utf8', timeout: 120_000});
  assert.equal(r.status, 0, `${r.error ?? ''}${r.stdout}${r.stderr}`);
});
