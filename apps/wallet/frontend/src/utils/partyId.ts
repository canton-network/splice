// Copyright © Splice contributors

export const shortenPartyId = (partyId: string): string => {
  const elements = partyId.split('::');
  if (elements.length === 2) {
    return `${elements[0]}::${elements[1].slice(0, 10)}…`;
  }
  return partyId;
};
