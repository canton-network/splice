// Copyright © Splice contributors

import CopyableIdentifier from './CopyableIdentifier';
import type { CopyableIdentifierOverflow, CopyableIdentifierSize } from './CopyableIdentifier';

interface MemberIdentifierProps {
  partyId: string;
  isYou: boolean;
  size: CopyableIdentifierSize;
  overflow?: CopyableIdentifierOverflow;
  maxWidth?: number;
  fullWidth?: boolean;
  'data-testid': string;
}

const MemberIdentifier: React.FC<MemberIdentifierProps> = ({
  partyId,
  isYou,
  size,
  overflow,
  maxWidth,
  fullWidth,
  'data-testid': testId,
}) => (
  <CopyableIdentifier
    value={partyId}
    copyValue={partyId}
    badge={isYou ? 'You' : undefined}
    size={size}
    overflow={overflow}
    maxWidth={maxWidth}
    fullWidth={fullWidth}
    data-testid={testId}
  />
);

export default MemberIdentifier;
