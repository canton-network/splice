// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import {
  AmountDisplay,
  DateDisplay,
  Loading,
  PartyId,
  AmuletPriceVote,
  DsoInfo,
  parseBigNumber,
} from '@canton-network/splice-common-frontend';
import { useIsMutating, useMutation, UseQueryResult } from '@tanstack/react-query';
import BigNumber from 'bignumber.js';
import React, { useCallback, useState } from 'react';

import EditIcon from '@mui/icons-material/Edit';
import {
  IconButton,
  Stack,
  Table,
  TableContainer,
  TableHead,
  TableBody,
  TableCell,
  TableRow,
  Typography,
  TextField,
  Button,
} from '@mui/material';

import { Numeric, Optional, Party } from '@daml/types';

import { useSvAdminClient } from '../../contexts/SvAdminServiceContext';
import { useDsoInfos } from '../../contexts/SvContext';
import { useAmuletPriceVotes } from '../../hooks/useAmuletPriceVotes';
import { useSvConfig } from '../../utils';

interface DesiredAmuletPriceProps {
  canEditVote: boolean;
}

const updateDesiredAmuletPriceMutationKey = ['updateDesiredAmuletPrice'];

const maybeBigNumber = (maybeNumeric: Optional<Numeric>) => {
  return maybeNumeric !== null ? new BigNumber(maybeNumeric) : undefined;
};

const DesiredAmuletPrice: React.FC<DesiredAmuletPriceProps> = ({ canEditVote }) => {
  const config = useSvConfig();
  const amuletPriceVotesQuery = useAmuletPriceVotes();
  const dsoInfosQuery = useDsoInfos();
  // Kept here, not in the edit section: the section is unmounted while a poll has failed, and a
  // price that is being typed must survive that.
  const [isReadyToEdit, setIsReadyToEdit] = useState<boolean>(false);
  const [curPriceText, setCurPriceText] = useState<string>('0');

  const getMemberName = useCallback(
    (partyId: string) => {
      const member = dsoInfosQuery.data?.dsoRules.payload.svs.get(partyId);
      return member ? member.name : '';
    },
    [dsoInfosQuery.data]
  );

  if (amuletPriceVotesQuery.isPending || dsoInfosQuery.isPending) {
    return <Loading />;
  }

  if (amuletPriceVotesQuery.isError || dsoInfosQuery.isError) {
    return <p>Error, something went wrong.</p>;
  }

  const svPartyId = dsoInfosQuery.data.svPartyId;

  const filteredVotes = canEditVote
    ? amuletPriceVotesQuery.data.filter(v => v.sv !== svPartyId)
    : amuletPriceVotesQuery.data;
  const otherAmuletPriceVotes = filteredVotes?.toSorted((a, b) => {
    return b.lastUpdatedAt.valueOf() - a.lastUpdatedAt.valueOf();
  });

  const amuletName = config.spliceInstanceNames.amuletName;

  return (
    <>
      {canEditVote && (
        <EditDesiredPriceSection
          svPartyId={svPartyId}
          amuletName={amuletName}
          isReadyToEdit={isReadyToEdit}
          curPriceText={curPriceText}
          setIsReadyToEdit={setIsReadyToEdit}
          setCurPriceText={setCurPriceText}
          dsoInfosQuery={dsoInfosQuery}
        />
      )}

      <Typography variant="h4" sx={{ mt: 6 }}>
        Desired {amuletName} Prices of {canEditVote ? 'Other ' : ''}Super Validators
      </Typography>
      <TableContainer>
        <Table style={{ tableLayout: 'fixed' }} className="sv-amulet-price-table">
          <TableHead>
            <TableRow>
              <TableCell>Super Validator</TableCell>
              <TableCell>Super Validator Party ID</TableCell>
              <TableCell>Desired {amuletName} Price</TableCell>
              <TableCell>Last Updated At</TableCell>
            </TableRow>
          </TableHead>
          <TableBody>
            {otherAmuletPriceVotes.map(amuletPriceVote => {
              return (
                <OtherAmuletPricesRow
                  key={amuletPriceVote.sv}
                  sv={amuletPriceVote.sv}
                  svName={getMemberName(amuletPriceVote.sv)}
                  amuletPrice={maybeBigNumber(amuletPriceVote.amuletPrice)!}
                  lastUpdatedAt={amuletPriceVote.lastUpdatedAt}
                />
              );
            })}
          </TableBody>
        </Table>
      </TableContainer>
    </>
  );
};

interface EditDesiredPriceSectionProps {
  svPartyId: string | undefined;
  amuletName: string;
  isReadyToEdit: boolean;
  curPriceText: string;
  setIsReadyToEdit: (isReadyToEdit: boolean) => void;
  setCurPriceText: (curPriceText: string) => void;
  dsoInfosQuery: UseQueryResult<DsoInfo, unknown>;
}

const EditDesiredPriceSection: React.FC<EditDesiredPriceSectionProps> = ({
  svPartyId,
  amuletName,
  isReadyToEdit,
  curPriceText,
  setIsReadyToEdit,
  setCurPriceText,
  dsoInfosQuery,
}) => {
  const amuletPriceVotesQuery = useAmuletPriceVotes();
  // Operator mode only: the desired price is set through the SV app.
  const { updateDesiredAmuletPrice } = useSvAdminClient();

  const isInvalidPrice = parseBigNumber(curPriceText).lte(0.0);

  const updateDesiredAmuletPriceMutation = useMutation({
    mutationKey: updateDesiredAmuletPriceMutationKey,
    mutationFn: () => {
      return updateDesiredAmuletPrice(parseBigNumber(curPriceText));
    },
    onSettled: async () => {
      setIsReadyToEdit(false);
    },
  });
  // Read from the mutation cache, not from the mutation above: this section is unmounted while a
  // poll has failed, and an update that is still in flight must keep the form hidden after the
  // remount, or it could be submitted a second time.
  const isUpdating = useIsMutating({ mutationKey: updateDesiredAmuletPriceMutationKey }) > 0;

  if (amuletPriceVotesQuery.isPending || dsoInfosQuery.isPending) {
    return <Loading />;
  }

  if (amuletPriceVotesQuery.isError || dsoInfosQuery.isError) {
    return <p>Error, something went wrong.</p>;
  }

  const curSvAmuletPriceVote: AmuletPriceVote | undefined = amuletPriceVotesQuery.data.find(
    v => v.sv === svPartyId
  );

  return (
    <>
      <Typography variant="h4" sx={{ mt: 6 }}>
        {`Your Desired ${amuletName} Price`}
      </Typography>
      {isReadyToEdit ? (
        isUpdating ? (
          <Loading />
        ) : (
          <Stack direction="row">
            <TextField
              error={isInvalidPrice}
              label="Amount"
              onChange={event => setCurPriceText(event.target.value)}
              value={curPriceText}
              type="text"
              id="desired-amulet-price-field"
            />
            <Button
              variant="contained"
              disabled={isInvalidPrice}
              onClick={() => updateDesiredAmuletPriceMutation.mutate()}
              id="update-amulet-price-button"
            >
              Update
            </Button>
            <Button
              variant="contained"
              color="warning"
              disabled={false}
              onClick={() => setIsReadyToEdit(false)}
              id="cancel-amulet-price-button"
            >
              Cancel
            </Button>
          </Stack>
        )
      ) : (
        <Typography id="cur-sv-amulet-price-usd" variant="h6">
          {curSvAmuletPriceVote?.amuletPrice ? (
            <AmountDisplay
              amount={maybeBigNumber(curSvAmuletPriceVote.amuletPrice)!}
              currency="USDUnit"
            />
          ) : (
            'Not Set'
          )}
          <IconButton
            onClick={() => {
              // set initial value for editing
              setCurPriceText(
                curSvAmuletPriceVote?.amuletPrice
                  ? curSvAmuletPriceVote.amuletPrice!
                  : // TODO(M3-73) If desired price is not yet set in this SV
                    // Current median value would be a better choice than 0.0 as a initial value for editing.
                    '0'
              );
              setIsReadyToEdit(true);
            }}
          >
            <EditIcon id="edit-amulet-price-button" fontSize={'small'} />
          </IconButton>
        </Typography>
      )}
    </>
  );
};

interface OtherAmuletPricesRowProps {
  svName: string;
  sv: Party;
  amuletPrice: BigNumber | undefined;
  lastUpdatedAt: Date;
}

const OtherAmuletPricesRow: React.FC<OtherAmuletPricesRowProps> = ({
  svName,
  sv,
  amuletPrice,
  lastUpdatedAt,
}) => {
  return (
    <TableRow className="amulet-price-table-row">
      <TableCell>{svName}</TableCell>
      <TableCell>
        <PartyId partyId={sv} className="sv-party" />
      </TableCell>
      <TableCell className="amulet-price">
        {amuletPrice ? <AmountDisplay amount={amuletPrice} currency="USDUnit" /> : 'Not Set'}
      </TableCell>
      <TableCell>
        <DateDisplay datetime={lastUpdatedAt.toISOString()} />
      </TableCell>
    </TableRow>
  );
};

export default DesiredAmuletPrice;
