/** @vitest-environment jsdom */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  assign: vi.fn(),
  revoke: vi.fn(),
  toastSuccess: vi.fn(),
  toastError: vi.fn(),
}))

vi.mock('@/api/client', () => ({
  reviewApi: {
    listReviewers: (...args: unknown[]) => mocks.list(...args),
    assignReviewer: (...args: unknown[]) => mocks.assign(...args),
    revokeReviewer: (...args: unknown[]) => mocks.revoke(...args),
  },
}))

vi.mock('react-i18next', async () => {
  const actual = await vi.importActual<typeof import('react-i18next')>('react-i18next')
  return {
    ...actual,
    useTranslation: () => ({
      t: (key: string, values?: Record<string, string>) =>
        values?.name ? `${key}:${values.name}` : values?.date ? `${key}:${values.date}` : key,
      i18n: { language: 'en' },
    }),
  }
})

vi.mock('@/shared/lib/date-time', () => ({
  formatLocalDateTime: (value: string) => `formatted:${value}`,
}))

vi.mock('@/shared/lib/toast', () => ({
  toast: {
    success: (...args: unknown[]) => mocks.toastSuccess(...args),
    error: (...args: unknown[]) => mocks.toastError(...args),
  },
}))

import { DesignatedReviewersSection } from './designated-reviewers-section'

function renderSection(props: { skillId?: number; disabled?: boolean } = {}) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, retryDelay: 0 } } })
  return render(
    <QueryClientProvider client={client}>
      <DesignatedReviewersSection skillId={props.skillId ?? 42} disabled={props.disabled} />
    </QueryClientProvider>,
  )
}

const reviewer = {
  userId: 'alice',
  displayName: 'Alice Example',
  assignedBy: 'carol',
  assignedAt: '2026-03-19T00:00:00Z',
}

describe('DesignatedReviewersSection', () => {
  beforeEach(() => {
    mocks.list.mockReset().mockResolvedValue({ skillId: 42, reviewers: [reviewer] })
    mocks.assign.mockReset()
    mocks.revoke.mockReset()
    mocks.toastSuccess.mockReset()
    mocks.toastError.mockReset()
  })

  afterEach(cleanup)

  it('loads the assignment list and renders a reviewer without a display name', async () => {
    mocks.list.mockResolvedValue({
      skillId: 42,
      reviewers: [reviewer, { userId: 'bob', displayName: null, assignedBy: null, assignedAt: '2026-03-20T00:00:00Z' }],
    })
    renderSection()

    await screen.findByText('Alice Example')
    expect(mocks.list).toHaveBeenCalledWith(42)
    expect(screen.getByText('review.designatedReviewers.userIdLabel: alice')).toBeTruthy()
    expect(screen.getByText(/review\.designatedReviewers\.assignedAt:formatted:2026-03-19T00:00:00Z/)).toBeTruthy()
    expect(screen.getByText(/review\.designatedReviewers\.assignedBy:carol/)).toBeTruthy()

    expect(screen.getByText('bob')).toBeTruthy()
    expect(screen.getByText('review.designatedReviewers.userIdLabel: bob')).toBeTruthy()
    const list = screen.getByTestId('designated-reviewers')
    expect(within(list).getAllByRole('listitem')).toHaveLength(2)
  })

  it('assigns a trimmed user ID and updates the list from the returned payload', async () => {
    mocks.assign.mockResolvedValue({
      skillId: 42,
      reviewers: [reviewer, { userId: 'bob', displayName: 'Bob Example', assignedBy: 'carol', assignedAt: '2026-03-21T00:00:00Z' }],
    })
    renderSection()
    await screen.findByText('Alice Example')

    fireEvent.change(screen.getByLabelText('review.designatedReviewers.userIdLabel'), { target: { value: '  bob  ' } })
    fireEvent.click(screen.getByTestId('designated-reviewers-assign'))

    await waitFor(() => expect(mocks.assign).toHaveBeenCalledWith(42, 'bob'))
    await screen.findByText('Bob Example')
    expect(mocks.toastSuccess).toHaveBeenCalledWith('review.designatedReviewers.assignSuccess')
    expect((screen.getByLabelText('review.designatedReviewers.userIdLabel') as HTMLInputElement).value).toBe('')
  })

  it('does not call the API for empty or whitespace-only input', async () => {
    renderSection()
    await screen.findByText('Alice Example')

    const input = screen.getByLabelText('review.designatedReviewers.userIdLabel')
    fireEvent.change(input, { target: { value: '   ' } })
    fireEvent.click(screen.getByTestId('designated-reviewers-assign'))

    expect(mocks.assign).not.toHaveBeenCalled()
    expect(mocks.toastError).toHaveBeenCalledWith('review.designatedReviewers.userRequired')
    expect(input.hasAttribute('disabled')).toBe(false)
  })

  it('rejects assigning a user who is already in the active list', async () => {
    renderSection()
    await screen.findByText('Alice Example')

    fireEvent.change(screen.getByLabelText('review.designatedReviewers.userIdLabel'), { target: { value: 'alice' } })
    fireEvent.click(screen.getByTestId('designated-reviewers-assign'))

    expect(mocks.assign).not.toHaveBeenCalled()
    expect(mocks.toastError).toHaveBeenCalledWith('review.designatedReviewers.alreadyAssigned')
  })

  it('revokes a reviewer and refreshes the list', async () => {
    mocks.revoke.mockResolvedValue(undefined)
    renderSection()
    await screen.findByText('Alice Example')

    mocks.list.mockResolvedValue({ skillId: 42, reviewers: [] })
    fireEvent.click(screen.getByTestId('designated-reviewer-revoke-alice'))

    await waitFor(() => expect(mocks.revoke).toHaveBeenCalledWith(42, 'alice'))
    await screen.findByText('review.designatedReviewers.empty')
    expect(mocks.list).toHaveBeenCalledTimes(2)
    expect(mocks.toastSuccess).toHaveBeenCalledWith('review.designatedReviewers.revokeSuccess')
  })

  it('shows an error state with retry when the list fails to load', async () => {
    mocks.list.mockRejectedValueOnce(new Error('denied'))
    renderSection()

    await screen.findByText('review.designatedReviewers.loadFailed')
    mocks.list.mockResolvedValue({ skillId: 42, reviewers: [reviewer] })
    fireEvent.click(screen.getByRole('button', { name: 'review.designatedReviewers.retry' }))
    await screen.findByText('Alice Example')
  })

  it('shows a safe error and keeps the form usable when assigning fails', async () => {
    mocks.assign.mockRejectedValue(new Error('forbidden'))
    renderSection()
    await screen.findByText('Alice Example')

    fireEvent.change(screen.getByLabelText('review.designatedReviewers.userIdLabel'), { target: { value: 'bob' } })
    fireEvent.click(screen.getByTestId('designated-reviewers-assign'))

    await waitFor(() => expect(mocks.toastError).toHaveBeenCalledWith('review.designatedReviewers.assignFailed', 'forbidden'))
    const input = screen.getByLabelText('review.designatedReviewers.userIdLabel') as HTMLInputElement
    expect(input.value).toBe('bob')
    expect(input.hasAttribute('disabled')).toBe(false)
    expect(screen.getByTestId('designated-reviewers-assign').hasAttribute('disabled')).toBe(false)
  })

  it('disables assignment and revocation while a request is pending', async () => {
    let resolveAssign: (value: unknown) => void = () => {}
    mocks.assign.mockReturnValue(new Promise((resolve) => { resolveAssign = resolve }))
    renderSection()
    await screen.findByText('Alice Example')

    fireEvent.change(screen.getByLabelText('review.designatedReviewers.userIdLabel'), { target: { value: 'bob' } })
    fireEvent.click(screen.getByTestId('designated-reviewers-assign'))

    await waitFor(() => expect(mocks.assign).toHaveBeenCalledOnce())
    expect(screen.getByTestId('designated-reviewers-assign').hasAttribute('disabled')).toBe(true)
    expect(screen.getByTestId('designated-reviewer-revoke-alice').hasAttribute('disabled')).toBe(true)

    resolveAssign({ skillId: 42, reviewers: [reviewer, { userId: 'bob', displayName: 'Bob Example', assignedBy: null, assignedAt: '2026-03-21T00:00:00Z' }] })
    await screen.findByText('Bob Example')
    expect(screen.getByTestId('designated-reviewers-assign').hasAttribute('disabled')).toBe(false)
  })

  it('disables the controls when the section is read-only', async () => {
    renderSection({ disabled: true })
    await screen.findByText('Alice Example')
    expect(screen.getByTestId('designated-reviewers-assign').hasAttribute('disabled')).toBe(true)
    expect(screen.getByTestId('designated-reviewer-revoke-alice').hasAttribute('disabled')).toBe(true)
  })
})
