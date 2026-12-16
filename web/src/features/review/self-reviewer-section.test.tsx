/** @vitest-environment jsdom */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({
  selfAssign: vi.fn(),
  selfRevoke: vi.fn(),
  listSelfSeat: vi.fn(),
  toastSuccess: vi.fn(),
  toastError: vi.fn(),
}))

vi.mock('@/api/client', () => ({
  reviewApi: {
    selfAssignReviewer: (...args: unknown[]) => mocks.selfAssign(...args),
    selfRevokeReviewer: (...args: unknown[]) => mocks.selfRevoke(...args),
    listSelfReviewerSeat: (...args: unknown[]) => mocks.listSelfSeat(...args),
  },
}))

vi.mock('react-i18next', async () => {
  const actual = await vi.importActual<typeof import('react-i18next')>('react-i18next')
  return {
    ...actual,
    useTranslation: () => ({
      t: (key: string, values?: Record<string, string>) => values?.name ? `${key}:${values.name}` : key,
      i18n: { language: 'en' },
    }),
  }
})

vi.mock('@/shared/lib/toast', () => ({
  toast: {
    success: (...args: unknown[]) => mocks.toastSuccess(...args),
    error: (...args: unknown[]) => mocks.toastError(...args),
  },
}))

import { SelfReviewerSection } from './self-reviewer-section'

function renderSection(props: { skillId?: number; userId?: string; disabled?: boolean } = {}) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, retryDelay: 0 } } })
  return render(
    <QueryClientProvider client={client}>
      <SelfReviewerSection skillId={props.skillId ?? 42} userId={props.userId ?? 'owner-1'} disabled={props.disabled} />
    </QueryClientProvider>,
  )
}

const selfSeat = { skillId: 42, reviewers: [{ userId: 'owner-1', displayName: 'Owner', assignedBy: 'owner-1', assignedAt: '2026-03-19T00:00:00Z' }] }

describe('SelfReviewerSection', () => {
  beforeEach(() => {
    mocks.selfAssign.mockReset().mockResolvedValue(selfSeat)
    mocks.selfRevoke.mockReset().mockResolvedValue({ skillId: 42, reviewers: [] })
    mocks.listSelfSeat.mockReset().mockResolvedValue({ skillId: 42, reviewers: [] })
    mocks.toastSuccess.mockReset()
    mocks.toastError.mockReset()
  })

  afterEach(cleanup)

  it('hydrates an already active self seat after a reload instead of offering to assign again', async () => {
    mocks.listSelfSeat.mockResolvedValue(selfSeat)
    renderSection()

    // The ACTIVE server seat must hydrate into the revoke control, never the assign one.
    await screen.findByTestId('self-reviewer-revoke')
    expect(mocks.listSelfSeat).toHaveBeenCalledWith(42)
    expect(screen.queryByTestId('self-reviewer-assign')).toBeNull()
  })

  it('keeps the assign control when the server reports no active self seat', async () => {
    renderSection()

    await waitFor(() => expect(mocks.listSelfSeat).toHaveBeenCalledWith(42))
    expect(await screen.findByTestId('self-reviewer-assign')).toBeTruthy()
    expect(screen.queryByTestId('self-reviewer-revoke')).toBeNull()
  })

  it('assigns the current user as reviewer and switches to the revoke control', async () => {
    renderSection()

    fireEvent.click(screen.getByTestId('self-reviewer-assign'))

    await waitFor(() => expect(mocks.selfAssign).toHaveBeenCalledWith(42))
    await screen.findByTestId('self-reviewer-revoke')
    expect(mocks.toastSuccess).toHaveBeenCalledWith('review.selfReviewer.assignSuccess')
  })

  it('revokes the current user seat and returns to the assign control', async () => {
    renderSection()
    fireEvent.click(screen.getByTestId('self-reviewer-assign'))
    await screen.findByTestId('self-reviewer-revoke')

    fireEvent.click(screen.getByTestId('self-reviewer-revoke'))

    await waitFor(() => expect(mocks.selfRevoke).toHaveBeenCalledWith(42))
    await screen.findByTestId('self-reviewer-assign')
    expect(mocks.toastSuccess).toHaveBeenCalledWith('review.selfReviewer.revokeSuccess')
  })

  it('reports a forbidden self-assignment without pretending it succeeded', async () => {
    mocks.selfAssign.mockRejectedValue(new Error('Access denied to skill: example-template'))
    renderSection()

    fireEvent.click(screen.getByTestId('self-reviewer-assign'))

    await waitFor(() => expect(mocks.toastError).toHaveBeenCalledWith(
      'review.selfReviewer.assignFailed',
      'Access denied to skill: example-template',
    ))
    expect(screen.queryByTestId('self-reviewer-revoke')).toBeNull()
    expect(screen.getByTestId('self-reviewer-assign')).toBeTruthy()
  })

  it('keeps the revoke control when revoke fails', async () => {
    renderSection()
    fireEvent.click(screen.getByTestId('self-reviewer-assign'))
    await screen.findByTestId('self-reviewer-revoke')

    mocks.selfRevoke.mockRejectedValue(new Error('boom'))
    fireEvent.click(screen.getByTestId('self-reviewer-revoke'))

    await waitFor(() => expect(mocks.toastError).toHaveBeenCalledWith('review.selfReviewer.revokeFailed', 'boom'))
    expect(screen.getByTestId('self-reviewer-revoke')).toBeTruthy()
  })

  it('disables both controls when asked', () => {
    renderSection({ disabled: true })
    expect(screen.getByTestId('self-reviewer-assign').hasAttribute('disabled')).toBe(true)
  })
})
