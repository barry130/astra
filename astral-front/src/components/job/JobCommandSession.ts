export type CommandRun<R, A extends unknown[]> = (
  requestId: string,
  signal: AbortSignal,
  ...args: A
) => Promise<R>;

export type CommandResult<R, A extends unknown[]> =
  | { kind: 'ignored' }
  | { kind: 'success'; value: R; args: A }
  | { kind: 'error'; failure: unknown };

/** Owns one logical command across uncertain transport retries. No React state is required. */
export class JobCommandSession<R, A extends unknown[]> {
  private intent: { requestId: string; run: CommandRun<R, A>; args: A } | null = null;
  private active: AbortController | null = null;

  constructor(
    private readonly createId: () => string,
    private readonly freezeIntent = false,
  ) {}

  get pending(): boolean {
    return this.active !== null;
  }

  get retained(): boolean {
    return this.intent !== null && !this.pending;
  }

  async submit(run: CommandRun<R, A>, args: A): Promise<CommandResult<R, A>> {
    if (this.active) return { kind: 'ignored' };
    this.intent ??= {
      requestId: this.createId(),
      run,
      args: this.freezeIntent ? structuredClone(args) : args,
    };
    const intent = this.intent;
    const invoke = this.freezeIntent ? intent.run : run;
    const input = this.freezeIntent ? intent.args : args;
    const controller = new AbortController();
    this.active = controller;
    try {
      const value = await invoke(intent.requestId, controller.signal, ...input);
      if (controller.signal.aborted) return { kind: 'ignored' };
      this.intent = null;
      return { kind: 'success', value, args: input };
    } catch (failure) {
      if (controller.signal.aborted) return { kind: 'ignored' };
      // COMMON001 may follow an ambiguous system failure; it does not prove non-commit.
      if (
        failure instanceof Error &&
        'errorCode' in failure &&
        typeof failure.errorCode === 'string' &&
        failure.errorCode &&
        failure.errorCode !== 'COMMON001'
      ) {
        this.intent = null;
      }
      return { kind: 'error', failure };
    } finally {
      if (this.active === controller) this.active = null;
    }
  }

  abort(): void {
    this.active?.abort();
    this.active = null;
    this.intent = null;
  }
}
