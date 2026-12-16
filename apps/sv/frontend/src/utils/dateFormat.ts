// Copyright © Splice contributors

import dayjs from 'dayjs';
import { dateTimeFormatISO } from '@canton-network/splice-common-frontend-utils';

export const formatDatetimeWithOffset = (d: dayjs.ConfigType): string =>
  dayjs(d).format(`${dateTimeFormatISO} [(UTC]Z[)]`);
