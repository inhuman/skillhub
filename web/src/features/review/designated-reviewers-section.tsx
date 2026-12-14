import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useId, useState, type FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { reviewApi, type ReviewAssignment, type ReviewTemplateReviewers } from '@/api/client'
import { formatLocalDateTime } from '@/shared/lib/date-time'
import { toast } from '@/shared/lib/toast'
import { Button } from '@/shared/ui/button'
import { Card } from '@/shared/ui/card'
import { Input } from '@/shared/ui/input'
import { Label } from '@/shared/ui/label'
import { resolveReviewActionErrorDescription } from './review-error'

const REVIEWERS_QUERY_KEY = 'review-template-reviewers'

function reviewersQueryKey(skillId: number) {
  return [REVIEWERS_QUERY_KEY, skillId] as const
}

function reviewerLabel(reviewer: ReviewAssignment) {
  return reviewer.displayName || reviewer.userId
}

/**
 * Admin-only panel for assigning extra reviewers to a skill's review template.
 * It only manages the assignment list; approve/reject permissions still come
 * from the server-provided `review.canReview` flag on the task itself.
 */
export function DesignatedReviewersSection({ skillId, disabled = false }: { skillId: number; disabled?: boolean }) {
  const { t, i18n } = useTranslation()
  const queryClient = useQueryClient()
  const inputId = useId()
  const [userId, setUserId] = useState('')

  const reviewersQuery = useQuery({
    queryKey: reviewersQueryKey(skillId),
    queryFn: () => reviewApi.listReviewers(skillId),
    retry: false,
    enabled: Number.isFinite(skillId),
  })

  const assignMutation = useMutation({
    mutationFn: (nextUserId: string) => reviewApi.assignReviewer(skillId, nextUserId),
    onSuccess: (data) => {
      queryClient.setQueryData<ReviewTemplateReviewers>(reviewersQueryKey(skillId), data)
      setUserId('')
      toast.success(t('review.designatedReviewers.assignSuccess'))
    },
    onError: (error) => {
      toast.error(t('review.designatedReviewers.assignFailed'), resolveReviewActionErrorDescription(error))
    },
  })

  const revokeMutation = useMutation({
    mutationFn: (nextUserId: string) => reviewApi.revokeReviewer(skillId, nextUserId),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: reviewersQueryKey(skillId) })
      toast.success(t('review.designatedReviewers.revokeSuccess'))
    },
    onError: (error) => {
      toast.error(t('review.designatedReviewers.revokeFailed'), resolveReviewActionErrorDescription(error))
    },
  })

  const reviewers = reviewersQuery.data?.reviewers ?? []
  const assignPending = assignMutation.isPending
  const revokePending = revokeMutation.isPending
  const controlsDisabled = disabled || assignPending || revokePending

  const submitAssignment = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    if (controlsDisabled) {
      return
    }
    const nextUserId = userId.trim()
    if (!nextUserId) {
      toast.error(t('review.designatedReviewers.userRequired'))
      return
    }
    if (reviewers.some((reviewer) => reviewer.userId === nextUserId)) {
      toast.error(t('review.designatedReviewers.alreadyAssigned'))
      return
    }
    assignMutation.mutate(nextUserId)
  }

  const revokeReviewer = (reviewer: ReviewAssignment) => {
    if (controlsDisabled) {
      return
    }
    revokeMutation.mutate(reviewer.userId)
  }

  return (
    <Card data-testid="designated-reviewers" className="space-y-4 p-4 sm:p-5">
      <div>
        <h2 className="text-base font-semibold">{t('review.designatedReviewers.title')}</h2>
        <p className="mt-1 text-sm text-muted-foreground">{t('review.designatedReviewers.description')}</p>
      </div>

      {reviewersQuery.isPending ? (
        <p role="status" className="text-sm text-muted-foreground">{t('review.designatedReviewers.loading')}</p>
      ) : reviewersQuery.isError ? (
        <div className="flex flex-wrap items-center gap-2">
          <p role="alert" className="text-sm text-destructive">{t('review.designatedReviewers.loadFailed')}</p>
          <Button
            type="button"
            size="sm"
            variant="outline"
            data-analytics-id="review.reviewers.retry"
            onClick={() => void reviewersQuery.refetch()}
          >
            {t('review.designatedReviewers.retry')}
          </Button>
        </div>
      ) : reviewers.length === 0 ? (
        <p className="text-sm text-muted-foreground">{t('review.designatedReviewers.empty')}</p>
      ) : (
        <ul className="divide-y rounded-lg border" data-testid="designated-reviewers-list">
          {reviewers.map((reviewer) => {
            const isRevoking = revokeMutation.isPending && revokeMutation.variables === reviewer.userId
            const name = reviewerLabel(reviewer)
            return (
              <li key={reviewer.userId} className="flex flex-wrap items-start justify-between gap-3 px-3 py-2.5 text-sm">
                <div className="min-w-0 break-words">
                  <p className="font-medium">{name}</p>
                  <p className="break-all text-xs text-muted-foreground">{t('review.designatedReviewers.userIdLabel')}: {reviewer.userId}</p>
                  <p className="text-xs text-muted-foreground">
                    {reviewer.assignedAt
                      ? t('review.designatedReviewers.assignedAt', { date: formatLocalDateTime(reviewer.assignedAt, i18n.language) })
                      : null}
                    {reviewer.assignedBy
                      ? ` · ${t('review.designatedReviewers.assignedBy', { name: reviewer.assignedBy })}`
                      : null}
                  </p>
                </div>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  data-analytics-id="review.reviewers.revoke"
                  data-testid={`designated-reviewer-revoke-${reviewer.userId}`}
                  aria-label={t('review.designatedReviewers.revokeLabel', { name })}
                  disabled={controlsDisabled}
                  onClick={() => revokeReviewer(reviewer)}
                >
                  {isRevoking ? t('review.designatedReviewers.revoking') : t('review.designatedReviewers.revoke')}
                </Button>
              </li>
            )
          })}
        </ul>
      )}

      <form className="flex flex-col gap-2 sm:flex-row sm:items-end" onSubmit={submitAssignment}>
        <div className="min-w-0 flex-1 space-y-1">
          <Label htmlFor={inputId} className="text-xs font-medium">{t('review.designatedReviewers.userIdLabel')}</Label>
          <Input
            id={inputId}
            data-analytics-id="review.reviewers.userId"
            data-testid="designated-reviewers-user-id"
            value={userId}
            placeholder={t('review.designatedReviewers.userIdPlaceholder')}
            autoComplete="off"
            disabled={disabled || assignPending || revokePending}
            onChange={(event) => setUserId(event.target.value)}
          />
        </div>
        <Button
          type="submit"
          size="sm"
          data-analytics-id="review.reviewers.assign"
          data-testid="designated-reviewers-assign"
          disabled={controlsDisabled}
        >
          {assignPending ? t('review.designatedReviewers.assigning') : t('review.designatedReviewers.assign')}
        </Button>
      </form>
    </Card>
  )
}
