// Copyright © Splice contributors

const EVENT = 'splice:auth-expired';

export const fireAuthExpired = (): void => {
  window.dispatchEvent(new Event(EVENT));
};

export const onAuthExpired = (handler: () => void): (() => void) => {
  window.addEventListener(EVENT, handler);
  return () => window.removeEventListener(EVENT, handler);
};
