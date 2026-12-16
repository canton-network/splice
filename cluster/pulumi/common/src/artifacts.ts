// Copyright © Splice contributors

type CnChartVersion =
  | { type: 'local' }
  | {
      type: 'remote';
      version: string;
    };

const CnChartVersion = {
  parse(version: string | undefined): CnChartVersion {
    return version && version.length > 0 && version !== 'local'
      ? {
          type: 'remote',
          version: version,
        }
      : { type: 'local' };
  },
  stringify(version: CnChartVersion): string {
    return version.type === 'remote' ? version.version : 'local';
  },
};

export { CnChartVersion };
