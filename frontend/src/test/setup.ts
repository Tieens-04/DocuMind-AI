import '@testing-library/jest-dom/vitest';

if (typeof globalThis.ResizeObserver === 'undefined') {
  globalThis.ResizeObserver = class ResizeObserver {
    private readonly callback: ResizeObserverCallback;

    constructor(callback: ResizeObserverCallback) {
      this.callback = callback;
    }

    observe(target: Element) {
      if (target instanceof HTMLElement && target.classList.contains('recharts-responsive-container')) {
        const entry = {
          target,
          contentRect: {
            width: 800,
            height: 320,
            top: 0,
            left: 0,
            bottom: 320,
            right: 800,
            x: 0,
            y: 0,
            toJSON() {
              return this;
            },
          } as DOMRectReadOnly,
          borderBoxSize: [] as unknown as ReadonlyArray<ResizeObserverSize>,
          contentBoxSize: [] as unknown as ReadonlyArray<ResizeObserverSize>,
          devicePixelContentBoxSize: [] as unknown as ReadonlyArray<ResizeObserverSize>,
        };
        queueMicrotask(() => this.callback([entry], this));
      }
    }

    unobserve() {}
    disconnect() {}
  };
}

if (typeof HTMLElement !== 'undefined') {
  Object.defineProperty(HTMLElement.prototype, 'clientWidth', {
    configurable: true,
    get() {
      return this.classList?.contains('recharts-responsive-container') ? 800 : 0;
    },
  });
  Object.defineProperty(HTMLElement.prototype, 'clientHeight', {
    configurable: true,
    get() {
      return this.classList?.contains('recharts-responsive-container') ? 320 : 0;
    },
  });
}
