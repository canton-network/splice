// Copyright © Splice contributors

import { sanitizeUrl as sanitize } from '@braintree/sanitize-url';

export const sanitizeUrl = (url: string): string => {
  if (isStringEmptyOrUndefined(url)) return '';

  return sanitize(url);
};

const isStringEmptyOrUndefined = (str: string | undefined | null): boolean => {
  return str === undefined || str === null || str.trim() === '';
};
