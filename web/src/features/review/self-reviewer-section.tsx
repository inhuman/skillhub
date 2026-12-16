import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { reviewApi, type ReviewTemplateReviewers } from '@/api/client'
import { toast } from '@/shared/lib/toast'
import { Button } from '@/shared/ui/button'
import { Card } from '@/shared/ui/card'
import { resolveReviewActionErrorDescription } from './review-error'

function includesCaller(data: ReviewTemplateReviewers | undefined, userId: string | undefined) {
  return Boolean(userId && data?.reviewers.some((reviewer) => reviewer.userId === userId))
}

/**
 * Owner entry point to become (or stop being) the designated reviewer of their own skill
 * template. The server allows only the responsible user to assign or revoke their own seat and
 * refuses every other user with 403; reviewer managers keep the admin panel.
 *
 * The current seat is hydrated from the session-only GET route, so a reload reflects the actual
 * server state instead of resetting to "assign myself" while the assignment is already ACTIVE.
 */
export function SelfReviewerSection({
  skillId,
  userId,
  disabled = false,
}: {
  skillId: number
  userId?: string
  disabled?: boolean
}) {
  const { t } = useTranslation()
  const queryClient = useQueryClient()
  const [selfAssigned, setSelfAssigned] = useState(false)

  const seatQuery = useQuery({
    queryKey: ['review-seat', 'self', skillId, userId],
    queryFn: () => reviewApi.listSelfReviewerSeat(skillId),
    staleTime: 0,
  })
  const hydratedSelfAssigned = includesCaller(seatQuery.data, userId)
  const showRevoke = selfAssigned || (hydratedSelfAssigned && !seatQuery.isLoading)

  const assignMutation = useMutation({
    mutationFn: () => reviewApi.selfAssignReviewer(skillId),
    onSuccess: (data) => {
      queryClient.setQueryData(['review-seat', 'self', skillId, userId], data)
      setSelfAssigned(includesCaller(data, userId))
      toast.success(t('review.selfReviewer.assignSuccess'))
    },
    onError: (error) => {
      toast.error(t('review.selfReviewer.assignFailed'), resolveReviewActionErrorDescription(error))
    },
  })

  const revokeMutation = useMutation({
    mutationFn: () => reviewApi.selfRevokeReviewer(skillId),
    onSuccess: (data) => {
      queryClient.setQueryData(['review-seat', 'self', skillId, userId], data)
      setSelfAssigned(includesCaller(data, userId))
      toast.success(t('review.selfReviewer.revokeSuccess'))
    },
    onError: (error) => {
      toast.error(t('review.selfReviewer.revokeFailed'), resolveReviewActionErrorDescription(error))
    },
  })

  const pending = assignMutation.isPending || revokeMutation.isPending
  const controlsDisabled = disabled || pending

  return (
    <Card data-testid="self-reviewer" className="space-y-3 p-4 sm:p-5">
      <div>
        <h2 className="text-base font-semibold">{t('review.selfReviewer.title')}</h2>
        <p className="mt-1 text-sm text-muted-foreground">{t('review.selfReviewer.description')}</p>
      </div>
      <div className="flex flex-wrap items-center gap-2">
        {showRevoke ? (
          <Button
            type="button"
            size="sm"
            variant="outline"
            data-testid="self-reviewer-revoke"
            disabled={controlsDisabled}
            onClick={() => revokeMutation.mutate()}
          >
            {revokeMutation.isPending ? t('review.selfReviewer.revoking') : t('review.selfReviewer.revoke')}
          </Button>
        ) : (
          <Button
            type="button"
            size="sm"
            data-testid="self-reviewer-assign"
            disabled={controlsDisabled}
            onClick={() => assignMutation.mutate()}
          >
            {assignMutation.isPending ? t('review.selfReviewer.assigning') : t('review.selfReviewer.assign')}
          </Button>
        )}
      </div>
    </Card>
  )
}
