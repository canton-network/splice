// Copyright © Splice contributors

import { Divider, Stack, Typography } from '@mui/material';

import { CREATE_PROPOSAL_FIELD_LABEL_SX } from '../../../constants/createProposalLayout';

interface DetailItemProps {
  label: string;
  value: React.ReactNode;
  labelId?: string;
  valueId?: string;
}

export const DetailItem: React.FC<DetailItemProps> = props => {
  const { label, value, labelId, valueId } = props;

  return (
    <Stack sx={{ gap: 3 }}>
      <Typography
        component="p"
        sx={CREATE_PROPOSAL_FIELD_LABEL_SX}
        id={labelId}
        data-testid={labelId}
      >
        {label}
      </Typography>
      {typeof value === 'string' ? (
        <Typography
          variant="body1"
          id={valueId}
          data-testid={valueId}
          sx={{ lineHeight: 1, fontSize: 16 }}
        >
          {value}
        </Typography>
      ) : (
        value
      )}
      <Divider sx={{ borderBottomWidth: 2 }} />
    </Stack>
  );
};
