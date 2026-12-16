// Copyright © Splice contributors

import { Alert } from '@mui/material';

interface ProposalSubmissionErrorProps {
  error: Error | null;
}

export const ProposalSubmissionError: React.FC<ProposalSubmissionErrorProps> = props => {
  const { error } = props;
  return error ? (
    <Alert
      severity="error"
      sx={{ color: 'white' }}
      data-testid="proposal-submission-error"
    >{`Submission failed: ${error.message}`}</Alert>
  ) : null;
};
