// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { z } from 'zod';

const beneficiary = z.object({ beneficiary: z.string(), rewardRatio: z.string() });
const assignment = z.object({
  svNodeName: z.string(),
  rewardWeight: z.string(),
  escrowBeneficiaries: z.array(z.object({ beneficiary: z.string(), rewardWeight: z.string() })),
  beneficiaries: z.array(beneficiary),
  defaultBeneficiary: z.string(),
});
const info = z.object({
  rightsOwnerParty: z.string(),
  svNodeAssignments: z.record(z.string(), assignment),
});
export const contract = z.object({
  contract: z.object({
    contract_id: z.string(),
    template_id: z.string(),
    created_event_blob: z.string(),
  }),
  domain_id: z.string().optional(),
});
export const owner = contract.extend({
  contract: contract.shape.contract.extend({
    payload: z.object({ dso: z.string(), name: z.string(), info }),
  }),
});
export type Contract = z.infer<typeof contract>;
export type Owner = z.infer<typeof owner>;
export type Info = z.infer<typeof info>;
export type Assignment = z.infer<typeof assignment>;

const assignmentDraft = z.object({
  defaultBeneficiary: z.string(),
  pendingBeneficiary: z.string(),
  beneficiaries: z.array(z.object({ beneficiary: z.string(), percent: z.string() })),
});
export type AssignmentDraft = z.infer<typeof assignmentDraft>;
export const draftSchema = z.object({
  contractId: z.string(),
  rightsOwnerParty: z.string(),
  assignments: z.record(z.string(), assignmentDraft),
});
export type Draft = z.infer<typeof draftSchema>;

const scale = 10n ** 10n;

export function formatBasisPoints(weight: bigint): string {
  const digits = weight.toString().padStart(5, '0');
  return `${digits.slice(0, -4)}_${digits.slice(-4)}`;
}

function decimal(value: bigint, places: number): string {
  const digits = value.toString().padStart(places + 1, '0');
  const fraction = digits.slice(-places).replace(/0+$/, '');
  return digits.slice(0, -places) + (fraction ? '.' + fraction : '');
}

function ratioUnits(ratio: string): bigint {
  const [whole, fraction = ''] = ratio.split('.');
  return BigInt(whole) * scale + BigInt(fraction.padEnd(10, '0'));
}

export function ratioPercent(ratio: string): string {
  return decimal(ratioUnits(ratio), 8);
}

export function percentUnits(value: string): bigint | undefined {
  const match = /^(\d+)(?:\.(\d{0,8}))?$/.exec(value);
  return match
    ? BigInt(match[1]) * (scale / 100n) + BigInt((match[2] ?? '').padEnd(8, '0'))
    : undefined;
}

export function totalPercent(rows: AssignmentDraft['beneficiaries']): string {
  return decimal(
    rows.reduce((sum, row) => sum + (percentUnits(row.percent) ?? 0n), 0n),
    8
  );
}

export function isParty(value: string): boolean {
  return /^[a-zA-Z0-9:_ -]+::[a-f0-9]{68}$/.test(value) && value.length <= 255;
}

export function createDraft(current: Owner): Draft {
  const { rightsOwnerParty, svNodeAssignments } = current.contract.payload.info;
  return {
    contractId: current.contract.contract_id,
    rightsOwnerParty,
    assignments: Object.fromEntries(
      Object.entries(svNodeAssignments).map(([id, value]) => [
        id,
        {
          defaultBeneficiary: value.defaultBeneficiary,
          pendingBeneficiary: '',
          beneficiaries: value.beneficiaries.map(row => ({
            beneficiary: row.beneficiary,
            percent: ratioPercent(row.rewardRatio),
          })),
        },
      ])
    ),
  };
}

export type Changes = {
  base: Info;
  newInfo: Info;
  rotating: boolean;
  updatedAssignments: string[];
  warnings: string[];
  nextParty: string;
};

export function changes(current: Owner, draft: Draft): Changes {
  const base = current.contract.payload.info;
  if (draft.contractId !== current.contract.contract_id) {
    throw new Error(
      'This contract changed on the ledger. Reset this draft to use the current contract.'
    );
  }
  const nextParty = draft.rightsOwnerParty.trim();
  if (!isParty(nextParty)) throw new Error('Enter a valid replacement party ID.');
  const rotating = nextParty !== base.rightsOwnerParty;
  const original = createDraft(current);
  const updatedAssignments: string[] = [];
  const warnings: string[] = [];
  const assignments = Object.entries(base.svNodeAssignments).map(([id, assignment]) => {
    const next = draft.assignments[id];
    if (!next || JSON.stringify(next) === JSON.stringify(original.assignments[id])) {
      if (rotating && [base.rightsOwnerParty, nextParty].includes(assignment.defaultBeneficiary)) {
        warnings.push(assignment.svNodeName);
      }
      return [id, assignment] as const;
    }
    const invalid = (message: string) => new Error(`${assignment.svNodeName} — ${message}`);
    if (next.pendingBeneficiary.trim()) throw invalid('Add or clear the pending beneficiary.');
    const defaultBeneficiary = next.defaultBeneficiary.trim();
    if (!isParty(defaultBeneficiary)) throw invalid('Enter a valid default beneficiary party ID.');
    if (next.beneficiaries.length > 20) throw invalid('At most 20 beneficiaries are allowed.');
    if (
      new Set(next.beneficiaries.map(row => row.beneficiary)).size !== next.beneficiaries.length
    ) {
      throw invalid('Each beneficiary must appear only once.');
    }
    let total = 0n;
    const beneficiaries = next.beneficiaries.map(row => {
      const units = percentUnits(row.percent);
      if (!isParty(row.beneficiary) || units === undefined || units <= 0n || units > scale) {
        throw invalid('Each beneficiary needs a party ID and a weight above 0% and at most 100%.');
      }
      total += units;
      return { beneficiary: row.beneficiary, rewardRatio: decimal(units, 10) };
    });
    if (total > scale) throw invalid('Total beneficiary weight must be at most 100%.');
    const defaultChanged = defaultBeneficiary !== assignment.defaultBeneficiary;
    if (
      (defaultChanged || rotating) &&
      (assignment.defaultBeneficiary === base.rightsOwnerParty || defaultBeneficiary === nextParty)
    ) {
      warnings.push(assignment.svNodeName);
    }
    const beneficiariesChanged =
      beneficiaries.length !== assignment.beneficiaries.length ||
      beneficiaries.some(
        (row, i) =>
          row.beneficiary !== assignment.beneficiaries[i].beneficiary ||
          ratioPercent(row.rewardRatio) !== original.assignments[id].beneficiaries[i].percent
      );
    if (!defaultChanged && !beneficiariesChanged) return [id, assignment] as const;
    updatedAssignments.push(id);
    return [id, { ...assignment, beneficiaries, defaultBeneficiary }] as const;
  });
  const newInfo: Info = {
    ...base,
    svNodeAssignments: Object.fromEntries(assignments),
  };
  return {
    base,
    newInfo,
    rotating,
    updatedAssignments,
    warnings,
    nextParty,
  };
}

export function summarize(owners: Owner[]): {
  nodes: number;
  assignments: number;
  weight: bigint;
  beneficiaryPercent?: string;
} {
  const assignments = owners.flatMap(item =>
    Object.values(item.contract.payload.info.svNodeAssignments)
  );
  const nodes = new Set(assignments.map(item => item.svNodeName)).size;
  let weight = 0n;
  let weightedBeneficiaryRatios = 0n;
  for (const assignment of assignments) {
    const assignmentWeight = BigInt(assignment.rewardWeight);
    weight += assignmentWeight;
    const ratio = assignment.beneficiaries.reduce(
      (sum, row) => sum + ratioUnits(row.rewardRatio),
      0n
    );
    weightedBeneficiaryRatios += assignmentWeight * ratio;
  }
  return {
    nodes,
    assignments: assignments.length,
    weight,
    beneficiaryPercent:
      weight === 0n ? undefined : decimal((weightedBeneficiaryRatios + weight / 2n) / weight, 8),
  };
}

export function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

export function draftStorageKey(owner: Owner): string {
  const { dso, name, info } = owner.contract.payload;
  return `splice-rights-owner-draft:${JSON.stringify([dso, name, info.rightsOwnerParty])}`;
}
