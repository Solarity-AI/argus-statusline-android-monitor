import {test} from 'node:test';
import assert from 'node:assert/strict';
import {dallasParts, decide, nextVersion} from './nightly-release.mjs';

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
