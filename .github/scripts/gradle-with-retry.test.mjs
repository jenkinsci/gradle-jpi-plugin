import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { gradleCommand, isRetryable, runLogged, runWithRetry } from './gradle-with-retry.mjs';

const resolutionFailure = (status) => `
FAILURE: Build failed with an exception.

* What went wrong:
A problem occurred configuring root project 'example'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not resolve com.squareup.okhttp3:okhttp:[3.0.0,4.0.0).
      > Could not HEAD 'https://repo.maven.apache.org/maven2/example/maven-metadata.xml'.
         > Received status code ${status} from server

* Try:
> Run with --stacktrace option to get the stack trace.
`;

for (const status of [429, 502, 503]) {
  test(`retries dependency resolution HTTP ${status}`, () => {
    assert.equal(isRetryable(resolutionFailure(status)), true);
  });
}

for (const [name, output] of [
  ['dependency resolution HTTP 404', resolutionFailure(404)],
  ['mixed permanent and transient HTTP errors', resolutionFailure(429).replace('* Try:', '> Received status code 404 from server\n\n* Try:')],
  ['a missing module alongside HTTP 503', resolutionFailure(503).replace('   > Could not resolve', `   > Could not find com.example:missing:1.0.
     Searched in the following locations:
       - https://repo.maven.apache.org/maven2/com/example/missing/1.0/missing-1.0.pom
     Required by:
         root project 'example'
   > Could not resolve`)],
  ['compilation error', '* What went wrong:\nExecution failed for task :compileJava.\n> Compilation failed.'],
  ['unrelated HTTP response', '* What went wrong:\nService returned HTTP 503.'],
  ['test failure containing nested resolution output', `${resolutionFailure(429)}\n* What went wrong:\nExecution failed for task ':test'.\n> There were failing tests.\n\n* Try:\n> See the report.`],
  ['mixed resolution and compilation failures', `${resolutionFailure(503)}\n* What went wrong:\nExecution failed for task ':compileJava'.\n> Compilation failed.`],
]) {
  test(`does not retry ${name}`, () => {
    assert.equal(isRetryable(output), false);
  });
}

function fixture(results) {
  const calls = [];
  return {
    calls,
    options: {
      runAttempt: async (args, attempt) => {
        calls.push({ args, attempt });
        return results.shift();
      },
      sleep: async (delay) => calls.push({ delay }),
      markRetried: () => calls.push({ retried: true }),
      report: () => {},
    },
  };
}

test('waits 30 then 60 seconds and stops after a successful third attempt', async () => {
  const { calls, options } = fixture([
    { code: 1, output: resolutionFailure(429) },
    { code: 1, output: resolutionFailure(503) },
    { code: 0, output: '' },
  ]);
  assert.equal(await runWithRetry(['check'], options), 0);
  assert.deepEqual(calls, [
    { args: ['check'], attempt: 1 },
    { retried: true },
    { delay: 30_000 },
    { args: ['check'], attempt: 2 },
    { retried: true },
    { delay: 60_000 },
    { args: ['check'], attempt: 3 },
  ]);
});

test('preserves the last exit code when both retries are exhausted', async () => {
  const { calls, options } = fixture(Array.from({ length: 3 }, () => ({ code: 7, output: resolutionFailure(502) })));
  assert.equal(await runWithRetry(['check'], options), 7);
  assert.equal(calls.filter((call) => call.attempt).length, 3);
});

for (const [name, result] of [
  ['success', { code: 0, output: resolutionFailure(429) }],
  ['test failure', { code: 1, output: 'There were failing tests.' }],
  ['termination signal', { code: 1, signal: 'SIGTERM', output: resolutionFailure(429) }],
]) {
  test(`stops immediately for ${name}`, async () => {
    const { calls, options } = fixture([result]);
    assert.equal(await runWithRetry(['build'], options), result.code);
    assert.equal(calls.length, 1);
  });
}

test('recognizes Windows line endings', () => {
  assert.equal(isRetryable(resolutionFailure(429).replaceAll('\n', '\r\n')), true);
});

test('streams and saves both outputs while preserving arguments and exit status', async () => {
  const directory = mkdtempSync(join(tmpdir(), 'gradle-retry-test-'));
  const log = join(directory, 'attempt-1.log');
  try {
    const result = await runLogged(process.execPath, [
      '-e', "process.stdout.write(process.argv[1]); process.stderr.write('stderr-marker'); process.exitCode = 23;",
      'argument with spaces & symbols',
    ], log);
    assert.equal(result.code, 23);
    assert.equal(result.signal, null);
    for (const output of [result.output, readFileSync(log, 'utf8')]) {
      assert.ok(output.includes('argument with spaces & symbols'));
      assert.ok(output.includes('stderr-marker'));
    }
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

for (const [platform, expected] of [
  ['linux', { command: './gradlew', args: ['clean', 'build'] }],
  ['darwin', { command: './gradlew', args: ['clean', 'build'] }],
  ['win32', { command: 'cmd.exe', args: ['/d', '/s', '/c', 'gradlew.bat', 'clean', 'build'] }],
]) {
  test(`selects the native Gradle launcher on ${platform}`, () => {
    assert.deepEqual(gradleCommand(['clean', 'build'], platform), expected);
  });
}

test('passes regression task names and flags to the Windows wrapper', () => {
  const args = [':jpi2:testGradle9.2.1-rc-1', '--max-workers=3'];
  assert.deepEqual(gradleCommand(args, 'win32').args, ['/d', '/s', '/c', 'gradlew.bat', ...args]);
});

test('rejects Windows shell interpretation', () => {
  for (const arg of ['build&echo', '%SECRET%', '!SECRET!', 'a b', '"quoted"', 'a|b', 'a>b']) {
    assert.throws(() => gradleCommand([arg], 'win32'), /without shell syntax/);
  }
});
