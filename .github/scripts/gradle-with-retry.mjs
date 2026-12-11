import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { appendFileSync, createWriteStream, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { finished } from 'node:stream/promises';
import { setTimeout } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

export function isRetryable(output) {
  const failures = output.split('* What went wrong:').slice(1)
    .map((section) => section.split(/\r?\n\* (?:Try:|Get more help)/)[0]);
  return failures.length > 0 && failures.every((failure) => {
    const statuses = [...failure.matchAll(/Received status code (\d{3})\b/g)].map((match) => Number(match[1]));
    return /Could not (?:resolve|download|get resource|GET|HEAD)|Failed to list versions/.test(failure)
      && !/Compilation failed|There were failing tests/.test(failure)
      && !/^[ \t]*(?:>[ \t]+)?Could not find\b/m.test(failure)
      && statuses.length > 0
      && statuses.every((status) => [429, 502, 503].includes(status));
  });
}

async function runAttempt(args, attempt) {
  const directory = join(process.env.RUNNER_TEMP ?? tmpdir(), 'gradle-retry');
  mkdirSync(directory, { recursive: true });
  const logPath = join(directory, `attempt-${attempt}.log`);
  console.log(`Gradle attempt ${attempt}; log: ${logPath}`);
  const launcher = gradleCommand(args);
  return runLogged(launcher.command, launcher.args, logPath);
}

export function gradleCommand(args, platform = process.platform) {
  if (platform !== 'win32') return { command: './gradlew', args };
  // cmd.exe is required for batch files. These workflows pass only task names
  // and simple flags; reject shell syntax instead of interpreting it.
  if (args.some((arg) => !/^[A-Za-z0-9:._=+-]+$/.test(arg))) {
    throw new Error('Windows Gradle arguments must be task names or simple flags without shell syntax');
  }
  return { command: 'cmd.exe', args: ['/d', '/s', '/c', 'gradlew.bat', ...args] };
}

export async function runLogged(command, args, logPath) {
  const log = createWriteStream(logPath);
  const chunks = [];
  const child = spawn(command, args, { stdio: ['inherit', 'pipe', 'pipe'] });
  for (const [source, destination] of [[child.stdout, process.stdout], [child.stderr, process.stderr]]) {
    source.on('data', (chunk) => {
      destination.write(chunk);
      log.write(chunk);
      chunks.push(chunk);
    });
  }
  try {
    const [code, signal] = await once(child, 'close');
    return { code: code ?? 1, signal, output: Buffer.concat(chunks).toString('utf8') };
  } finally {
    log.end();
    await finished(log);
  }
}

export async function runWithRetry(args, {
  runAttempt: execute = runAttempt,
  sleep = setTimeout,
  markRetried = () => {
    if (process.env.GITHUB_OUTPUT) appendFileSync(process.env.GITHUB_OUTPUT, 'retried=true\n');
  },
  report = console.log,
} = {}) {
  const delays = [30_000, 60_000];
  for (let attempt = 1; ; attempt++) {
    const result = await execute(args, attempt);
    if (result.code === 0 || result.signal || attempt > delays.length || !isRetryable(result.output)) {
      return result.code;
    }
    const delay = delays[attempt - 1];
    markRetried();
    report(`Dependency download returned HTTP 429, 502 or 503; retrying in ${delay / 1000}s (${attempt}/2).`);
    await sleep(delay);
  }
}

if (fileURLToPath(import.meta.url) === resolve(process.argv[1] ?? '')) {
  try {
    process.exitCode = await runWithRetry(process.argv.slice(2));
  } catch (error) {
    console.error(error);
    process.exitCode = 1;
  }
}
