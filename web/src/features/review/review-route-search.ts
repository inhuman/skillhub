import { parseReviewCenterFilters, reviewCenterSearch, REVIEW_STATUSES, type ReviewCenterStatus, type ReviewCenterKind, type ReviewCenterOrigin, type ReviewCenterFilters } from './review-center-filters'

export interface ReviewRouteSearch {
  memberStatus?: ReviewCenterStatus
  memberQ?: string
  reviewView?: 'rows' | 'snapshots'
  snapshotId?: number
  groupPage?: number
  q?: string
  namespace?: string
  status?: ReviewCenterStatus
  reviewKind?: ReviewCenterKind
  scanVerdict?: ReviewCenterFilters['scanVerdict']
  originType?: ReviewCenterOrigin
  sortDirection?: 'ASC' | 'DESC'
  page?: number
  type?: 'skill' | 'profile' | 'sync'
  /** Trusted internal return path for entries that open a review from outside the queue. */
  returnTo?: string
}

/** Preserve queue context while keeping detail returns on a fixed, trusted route. */
export function validateReviewSearch(search: Record<string, unknown>): ReviewRouteSearch {
  const candidate = typeof search.page === 'string' && search.page.trim() ? Number(search.page) : search.page
  const page = typeof candidate === 'number' && Number.isSafeInteger(candidate) && candidate > 0 ? candidate : 0
  return {
    ...reviewCenterSearch(parseReviewCenterFilters(search), page),
    memberStatus: REVIEW_STATUSES.find(status => status === search.memberStatus),
    memberQ: typeof search.memberQ === 'string' ? search.memberQ.trim().slice(0, 200) || undefined : undefined,
    reviewView: search.reviewView === 'rows' || search.reviewView === 'snapshots' ? search.reviewView : undefined,
    snapshotId: Number.isSafeInteger(Number(search.snapshotId)) && Number(search.snapshotId) > 0 ? Number(search.snapshotId) : undefined,
    groupPage: Number.isSafeInteger(Number(search.groupPage)) && Number(search.groupPage) >= 0 ? Number(search.groupPage) : undefined,
    type: search.type === 'skill' || search.type === 'profile' || search.type === 'sync' ? search.type : undefined,
    returnTo: typeof search.returnTo === 'string' && search.returnTo.startsWith('/')
      && !search.returnTo.startsWith('//') ? search.returnTo.slice(0, 300) || undefined : undefined,
  }
}

export function buildReviewReturnPath(search: Record<string, unknown>, namespaceSlug?: string): string {
  const normalized = validateReviewSearch({ ...search, namespace: search.namespace ?? namespaceSlug })
  if (normalized.returnTo) {
    return normalized.returnTo
  }
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(normalized)) {
    if (value !== undefined && key !== 'snapshotId' && key !== 'returnTo') params.set(key, String(value))
  }
  const path = normalized.snapshotId ? `/dashboard/reviews/repositories/${normalized.snapshotId}` : '/dashboard/reviews'
  return `${path}${params.size ? `?${params.toString()}` : ''}`
}
