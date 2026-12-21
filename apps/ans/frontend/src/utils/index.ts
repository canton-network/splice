// Copyright © Splice contributors
export * from './config';

export const toEntryNameSuffix: (nameServiceNameAcronym: string) => string = (
  nameServiceNameAcronym: string
) => `.unverified.${nameServiceNameAcronym.toLowerCase()}`;
export const toFullEntryName: (name: string, suffix: string) => string = (
  name: string,
  suffix: string
) => `${name}${suffix}`;
