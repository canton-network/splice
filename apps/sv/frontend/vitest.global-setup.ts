// Copyright © Splice contributors

export const setup: () => void = (): void => {
  process.env.TZ = 'Etc/GMT-2'; // setting the timezone to UTC+2 (Etc/GMT-2 uses inverted signs)
};
