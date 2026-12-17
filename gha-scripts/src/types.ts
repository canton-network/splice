import type { context, getOctokit } from '@actions/github'

export type Github = ReturnType<typeof getOctokit>
export type Context = typeof context
