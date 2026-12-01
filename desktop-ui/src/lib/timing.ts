export interface DebouncedController<TArgs extends unknown[]> {
  call: (...args: TArgs) => void;
  cancel: () => void;
  flush: () => void;
}

export function createDebouncedCallback<TArgs extends unknown[]>(
  fn: (...args: TArgs) => void,
  delayMs: number,
): DebouncedController<TArgs> {
  let timer: ReturnType<typeof setTimeout> | null = null;
  let pendingArgs: TArgs | null = null;

  const cancel = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
    pendingArgs = null;
  };

  const flush = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
    if (pendingArgs !== null) {
      const args = pendingArgs;
      pendingArgs = null;
      fn(...args);
    }
  };

  const call = (...args: TArgs) => {
    pendingArgs = args;
    if (timer !== null) {
      clearTimeout(timer);
    }
    timer = setTimeout(() => {
      timer = null;
      const latest = pendingArgs;
      pendingArgs = null;
      if (latest !== null) {
        fn(...latest);
      }
    }, delayMs);
  };

  return { call, cancel, flush };
}

export interface ThrottledController<TArgs extends unknown[]> {
  call: (...args: TArgs) => void;
  flush: (...args: TArgs) => void;
  cancel: () => void;
}

/**
 * Leading + trailing throttle so initial clicks/keysteps dispatch immediately while
 * continuous drag events coalesce to at most once per `intervalMs`.
 */
export function createLeadingTrailingThrottle<TArgs extends unknown[]>(
  fn: (...args: TArgs) => void,
  intervalMs: number,
): ThrottledController<TArgs> {
  let lastInvokeMs = -Infinity;
  let timer: ReturnType<typeof setTimeout> | null = null;
  let trailingArgs: TArgs | null = null;

  const cancel = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
    trailingArgs = null;
  };

  const invoke = (args: TArgs) => {
    lastInvokeMs = Date.now();
    trailingArgs = null;
    fn(...args);
  };

  const call = (...args: TArgs) => {
    const now = Date.now();
    const remaining = intervalMs - (now - lastInvokeMs);
    if (remaining <= 0) {
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
      invoke(args);
      return;
    }
    trailingArgs = args;
    if (timer === null) {
      timer = setTimeout(() => {
        timer = null;
        if (trailingArgs !== null) {
          invoke(trailingArgs);
        }
      }, remaining);
    }
  };

  const flush = (...args: TArgs) => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
    invoke(args);
  };

  return { call, flush, cancel };
}
