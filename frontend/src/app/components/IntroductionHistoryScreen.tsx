import { useState, useEffect } from "react";
import { Button } from "./ui/button";
import { Heart, Clock, CheckCircle2, XCircle, MessageSquare, Send, Users, ChevronLeft, Sparkles, MessageCircle } from "lucide-react";
import { api } from "../../lib/api/apiClient";
import { toast } from "sonner";
import { FirstMessageSuggestionModal } from "./intro/FirstMessageSuggestionModal";
import { PostMatchFeedbackSheet } from "./match/PostMatchFeedbackSheet";
import { InfoHint } from "./InfoHint";
import { ChatThread } from "./chat/ChatThread";

interface MatchRequest {
  id: string;
  requesterId: string;
  requesterNickname: string | null;
  requesterRealName: string | null;
  targetUserId: string;
  targetNickname: string | null;
  targetRealName: string | null;
  matchmakerId: string;
  matchmakerName: string | null;
  message: string | null;
  matchmakerMessage: string | null;
  offeredPoints?: number;
  status: string;
  createdAt: string;
  updatedAt: string;
}

interface MatchRequestWithRole extends MatchRequest {
  myRole: "requester" | "target";
}

/** ADR 0078 — Pick direct는 matchmakerId===requesterId 또는 표시명 팔리 */
function isPalliMatchmaker(request: Pick<MatchRequest, "matchmakerId" | "requesterId" | "matchmakerName">): boolean {
  return request.matchmakerName === "팔리" || request.matchmakerId === request.requesterId;
}

function matchmakerLabel(request: Pick<MatchRequest, "matchmakerId" | "requesterId" | "matchmakerName">): string {
  return isPalliMatchmaker(request) ? "팔리" : (request.matchmakerName ?? "주선자");
}

interface RelationshipStatus {
  requestId: string;
  stage: string;
  message: string | null;
  encouragementMessage: string | null;
  updatedAt: string;
  photoFeedback: string | null;
  myMeetingFeedback: string | null;  // MEET_AGAIN / UNSURE / NOT_FOR_ME (ADR 0051)
  // 매칭 성사 후 교환되는 상대 연락처 (ADR 0065) — 당사자에게만 백엔드가 채워줌
  partnerName?: string | null;
  partnerPhone?: string | null;
  partnerKakaoId?: string | null;
  unreadCount?: number;
}

interface ActiveChat {
  requestId: string;
  partnerName: string;
  readOnly: boolean;
}

const PHOTO_FEEDBACK_OPTIONS = [
  { value: "VERY_SIMILAR", label: "사진과 매우 비슷해요", emoji: "😍" },
  { value: "SIMILAR", label: "사진과 비슷해요", emoji: "😊" },
  { value: "DIFFERENT", label: "사진과 조금 달라요", emoji: "🤔" },
  { value: "VERY_DIFFERENT", label: "사진과 많이 달라요", emoji: "😅" },
];

const STAGE_STEPS = [
  { key: "MATCHED", label: "매칭 성사", emoji: "🎉" },
  { key: "CONTACTS_EXCHANGED", label: "연락 시작", emoji: "💬" },
  { key: "MET", label: "만남 완료", emoji: "☕" },
  { key: "DATING", label: "연애 중", emoji: "💕" },
];

// 만남 피드백 설문 (ADR 0051) — MET 단계에서 양쪽이 1회씩 답변. 한쪽이라도 NOT_FOR_ME → 종결.
const MEETING_INTENT_OPTIONS = [
  { value: "MEET_AGAIN", label: "다시 만나고 싶어요" },
  { value: "UNSURE", label: "잘 모르겠어요" },
  { value: "NOT_FOR_ME", label: "인연이 아닌 것 같아요" },
];

type TabType = "pending" | "completed";

export function IntroductionHistoryScreen({
  onBack,
  onViewProfile,
  onNavigateToReceivedNudges,
}: {
  onBack?: () => void;
  onViewProfile?: (userId: string) => void;
  onNavigateToReceivedNudges?: () => void;
}) {
  const [activeTab, setActiveTab] = useState<TabType>("pending");
  const [pendingItems, setPendingItems] = useState<MatchRequestWithRole[]>([]);
  const [completedItems, setCompletedItems] = useState<RelationshipStatus[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [updatingStage, setUpdatingStage] = useState<string | null>(null);
  const [submittingFeedback, setSubmittingFeedback] = useState<string | null>(null);
  const [submittingMeeting, setSubmittingMeeting] = useState<string | null>(null);
  // S-002 — 첫 메시지 추천 모달. 상대 이름을 함께 보관 (null = 닫힘)
  const [firstMessageName, setFirstMessageName] = useState<string | null>(null);
  // 만남 후 주선자 후기 (ADR 0050)
  const [feedbackSheetFor, setFeedbackSheetFor] = useState<string | null>(null);
  const [feedbackDone, setFeedbackDone] = useState<Set<string>>(new Set());
  const [activeChat, setActiveChat] = useState<ActiveChat | null>(null);
  const [showRejectionRecovery, setShowRejectionRecovery] = useState(false);
  // 알림을 놓쳐도 도달할 수 있게 하는 상시 진입점 (받은 연결 제안)
  const [pendingNudgeCount, setPendingNudgeCount] = useState(0);

  useEffect(() => {
    fetchData();
  }, []);

  useEffect(() => {
    api.get<{ nudges: { status: string; myResponse: boolean | null }[] }>("/api/v1/matchmakers/me/nudges/received")
      .then((res) => {
        const actionable = (res.nudges ?? []).filter((n) => n.status === "PENDING" && n.myResponse === null);
        setPendingNudgeCount(actionable.length);
      })
      .catch(() => { /* 진입점 배너만 숨김 */ });
  }, []);

  const fetchData = async () => {
    try {
      setIsLoading(true);
      const [requesterRes, targetRes, relRes] = await Promise.all([
        api.get<any>("/api/v1/matchmaking/requests/pending").catch(() => ({ requests: [] })),
        api.get<any>("/api/v1/matchmaking/requests/target/pending").catch(() => ({ requests: [] })),
        api.get<RelationshipStatus[]>("/api/v1/relationships").catch(() => []),
      ]);

      // 역할 태깅 후 병합 (중복 시 requester 우선)
      const requesterItems: MatchRequestWithRole[] = (requesterRes.requests || []).map(
        (r: MatchRequest) => ({ ...r, myRole: "requester" as const })
      );
      const targetItems: MatchRequestWithRole[] = (targetRes.requests || []).map(
        (r: MatchRequest) => ({ ...r, myRole: "target" as const })
      );
      const map = new Map<string, MatchRequestWithRole>();
      targetItems.forEach(r => map.set(r.id, r));
      requesterItems.forEach(r => map.set(r.id, r)); // requester 우선
      setPendingItems(Array.from(map.values()));
      setCompletedItems(Array.isArray(relRes) ? relRes : []);
    } catch {
      toast.error("소개 이력을 불러오는데 실패했습니다");
    } finally {
      setIsLoading(false);
    }
  };

  const handleTargetAccept = async (requestId: string) => {
    try {
      await api.put(`/api/v1/matchmaking/requests/${requestId}/target/accept`, { message: null });
      toast.success("매칭을 수락했습니다");
      fetchData();
    } catch {
      toast.error("수락에 실패했습니다");
    }
  };

  const handleTargetReject = async (requestId: string) => {
    try {
      await api.put(`/api/v1/matchmaking/requests/${requestId}/target/reject`, { message: null });
      toast.info("매칭을 거절했습니다.");
      setShowRejectionRecovery(true);
      fetchData();
    } catch {
      toast.error("거절에 실패했습니다");
    }
  };

  const updateRelationshipStage = async (requestId: string, stage: string) => {
    setUpdatingStage(requestId + stage);
    try {
      const res = await api.put<RelationshipStatus & { conflict?: boolean }>(
        `/api/v1/relationships/${requestId}/stage`,
        { stage }
      );
      // 상대가 이미 단계를 바꿔둔 경우 — 덮어쓰지 않고 현재 단계를 안내
      if (res?.conflict) {
        const label = STAGE_STEPS.find(s => s.key === res.stage)?.label ?? res.stage;
        toast.info(`이미 '${label}' 상태로 바뀌었어요`);
      } else {
        toast.success("업데이트되었습니다!");
      }
      fetchData();
    } catch {
      toast.error("업데이트에 실패했습니다");
    } finally {
      setUpdatingStage(null);
    }
  };

  // 만남 피드백 설문 제출 (ADR 0051). 한쪽이라도 NOT_FOR_ME 면 백엔드가 관계를 ENDED 로 종결.
  const submitMeetingFeedback = async (requestId: string, intent: string) => {
    setSubmittingMeeting(requestId);
    try {
      const res = await api.post<RelationshipStatus>(
        `/api/v1/relationships/${requestId}/meeting-feedback`,
        { intent }
      );
      if (res?.stage === "ENDED") {
        toast.info("이번 인연은 여기서 마무리됐어요");
      } else {
        toast.success("소중한 피드백 고마워요!");
      }
      fetchData();
    } catch {
      toast.error("피드백 제출에 실패했습니다");
    } finally {
      setSubmittingMeeting(null);
    }
  };

  const submitPhotoFeedback = async (requestId: string, feedback: string) => {
    setSubmittingFeedback(requestId);
    try {
      await api.post(`/api/v1/relationships/${requestId}/photo-feedback`, { feedback });
      toast.success("피드백이 제출되었습니다!");
      fetchData();
    } catch {
      toast.error("피드백 제출에 실패했습니다");
    } finally {
      setSubmittingFeedback(null);
    }
  };

  // 연락처 복사 (ADR 0065 핸드오프)
  const copyContact = async (value: string, label: string) => {
    try {
      await navigator.clipboard.writeText(value);
      toast.success(`${label}를 복사했어요`);
    } catch {
      toast.error("복사에 실패했어요. 길게 눌러 직접 복사해주세요");
    }
  };

  // getStatusBadge → RequestTimeline 컴포넌트로 대체

  const actionNeeded = pendingItems.filter(r => r.status === "MATCHMAKER_APPROVED" && r.myRole === "target").length;

  if (isLoading) {
    return (
      <div className="min-h-screen bg-background flex items-center justify-center">
        <div className="animate-spin rounded-full h-8 w-8 border-b-2 border-primary" />
      </div>
    );
  }

  return (
    <div className="min-h-screen bg-background pb-24">
      {/* 통일 헤더 (ADR 0014) */}
      <header className="sticky top-0 z-20 bg-card/95 backdrop-blur border-b border-border pt-safe-top">
        <div className="max-w-2xl mx-auto px-5 h-16 flex items-center justify-between">
          <div className="flex items-center gap-2">
            {onBack && (
              <button onClick={onBack} className="p-1.5 rounded-full hover:bg-muted/50 transition-colors -ml-1.5">
                <ChevronLeft className="w-5 h-5" />
              </button>
            )}
            <h1 className="text-lg font-bold text-foreground">인연</h1>
          </div>
          {actionNeeded > 0 && (
            <span className="text-xs font-semibold text-primary bg-brand-soft rounded-full px-2.5 py-1">
              응답 필요 {actionNeeded}건
            </span>
          )}
        </div>
      </header>

      {/* Tabs — 홈(소개) 세그먼트 스타일 통일 */}
      <div className="max-w-2xl mx-auto px-5 pt-4">
        <div className="flex gap-1 p-1 rounded-2xl bg-surface-sunken">
          {(["pending", "completed"] as TabType[]).map(tab => {
            const isActive = activeTab === tab;
            const label = tab === "pending" ? "진행 중" : "매칭 완료";
            const count = tab === "pending" ? pendingItems.length : completedItems.length;
            const Icon = tab === "pending" ? Clock : Heart;
            return (
              <button
                key={tab}
                onClick={() => setActiveTab(tab)}
                className={`flex-1 py-2 rounded-xl text-sm font-semibold transition-colors flex items-center justify-center gap-1.5 ${
                  isActive ? "bg-card text-foreground shadow-card" : "text-muted-foreground"
                }`}
              >
                <Icon className="w-3.5 h-3.5" />
                {label}
                {count > 0 && (
                  <span className={`text-xs font-bold min-w-[16px] h-4 px-1 rounded-full inline-flex items-center justify-center ${
                    isActive ? "bg-brand-soft text-brand-strong" : "bg-muted text-muted-foreground"
                  }`}>
                    {count}
                  </span>
                )}
              </button>
            );
          })}
        </div>
      </div>

      <div className="max-w-2xl mx-auto px-5 pt-3">
        {/* ── 진행 중 탭 ── */}
        {activeTab === "pending" && (
          <>
            {pendingNudgeCount > 0 && onNavigateToReceivedNudges && (
              <button
                type="button"
                onClick={onNavigateToReceivedNudges}
                className="w-full mb-3 rounded-2xl border border-brand-strong/30 bg-brand-soft px-4 py-3.5 flex items-center gap-3 text-left"
              >
                <div className="w-9 h-9 rounded-xl bg-brand-strong/10 flex items-center justify-center shrink-0">
                  <Users className="w-4 h-4 text-brand-strong" />
                </div>
                <div className="flex-1 min-w-0">
                  <p className="text-sm font-semibold text-foreground">
                    지인이 이어준 연결 {pendingNudgeCount}건
                  </p>
                  <p className="text-xs text-muted-foreground mt-0.5">
                    수락하면 서로에게 소개가 시작돼요
                  </p>
                </div>
                <ChevronLeft className="w-4 h-4 text-muted-foreground rotate-180 shrink-0" />
              </button>
            )}
            {showRejectionRecovery && (
              <div className="mb-3 rounded-2xl border border-border bg-brand-soft px-4 py-3.5 space-y-2">
                <p className="text-sm font-semibold text-foreground">이건 당신 잘못이 아니에요</p>
                <p className="text-xs text-muted-foreground leading-relaxed">
                  거절은 자연스러운 과정이에요. 홈에서 팔리의 추천으로 다른 인연을 만나보세요.
                </p>
                <button
                  type="button"
                  onClick={() => setShowRejectionRecovery(false)}
                  className="text-xs font-bold text-brand-strong"
                >
                  알겠어요
                </button>
              </div>
            )}
            {pendingItems.length === 0 ? (
              <div className="py-16 flex flex-col items-center gap-4 text-center">
                <div className="w-16 h-16 rounded-2xl bg-muted flex items-center justify-center">
                  <Send className="w-7 h-7 text-muted-foreground opacity-50" />
                </div>
                <div>
                  <p className="font-medium text-muted-foreground">진행 중인 소개가 없어요</p>
                  <p className="text-sm text-muted-foreground/70 mt-1">
                    홈 피드에서 마음에 드는 분께<br />소개 요청을 해보세요
                  </p>
                </div>
              </div>
            ) : (
              <div className="space-y-3">
                {pendingItems.map(request => {
                  const isActionNeeded = request.status === "MATCHMAKER_APPROVED" && request.myRole === "target";
                  return (
                    <div
                      key={request.id}
                      className={`bg-card rounded-2xl border overflow-hidden ${
                        isActionNeeded ? "border-primary/40 shadow-sm shadow-primary/10" : "border-border/60"
                      }`}
                    >
                      {isActionNeeded && (
                        <div className="bg-primary/5 px-4 py-2 border-b border-primary/15">
                          <p className="text-xs font-semibold text-primary">💌 소개 요청이 왔어요</p>
                        </div>
                      )}
                      <div className="p-4 space-y-4">
                        {/* Header */}
                        <div className="flex items-start justify-between gap-2">
                          <div>
                            <p className="font-semibold text-sm">
                              {request.myRole === "requester"
                                ? (request.targetNickname || request.targetRealName || "상대방")
                                : "소개 요청"
                              }
                            </p>
                            <p className="text-xs text-muted-foreground mt-0.5">
                              {isPalliMatchmaker(request)
                                ? "팔리 주선 · "
                                : `${matchmakerLabel(request)}님 주선 · `}
                              {new Date(request.createdAt).toLocaleDateString("ko-KR", { month: "long", day: "numeric" })}
                            </p>
                          </div>
                          {(request.offeredPoints ?? 0) > 0 && request.myRole === "requester" && (
                            <span className="text-xs font-bold text-primary bg-brand-soft rounded-full px-2 py-0.5">
                              {request.offeredPoints}P 제안
                            </span>
                          )}
                        </div>

                        {/* Timeline */}
                        <RequestTimeline request={request} />

                        {/* Matchmaker message */}
                        {request.matchmakerMessage && (
                          <div className="bg-secondary rounded-xl p-3 flex gap-2">
                            <MessageSquare className="w-3.5 h-3.5 text-primary flex-shrink-0 mt-0.5" />
                            <div>
                              <p className="text-xs text-muted-foreground mb-0.5">
                                {isPalliMatchmaker(request) ? "팔리의 한마디" : "주선자 메시지"}
                              </p>
                              <p className="text-sm">{request.matchmakerMessage}</p>
                            </div>
                          </div>
                        )}

                        {/* Target action buttons — 수락 전 상대 프로필 + 주선자 메시지 확인 */}
                        {isActionNeeded && (
                          <div className="space-y-2 pt-1">
                            <Button
                              variant="outline"
                              className="w-full h-10"
                              onClick={() => onViewProfile?.(request.requesterId)}
                            >
                              <Users className="w-4 h-4 mr-1.5" /> 상대방 프로필 먼저 보기
                            </Button>
                            <div className="flex gap-2">
                              <Button variant="outline" className="flex-1 h-10" onClick={() => handleTargetReject(request.id)}>
                                거절
                              </Button>
                              <Button className="flex-1 h-10" onClick={() => handleTargetAccept(request.id)}>
                                수락하기
                              </Button>
                            </div>
                          </div>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </>
        )}

        {/* ── 매칭 완료 탭 ── */}
        {activeTab === "completed" && (
          <>
            {completedItems.length === 0 ? (
              <div className="py-16 flex flex-col items-center gap-4 text-center">
                <div className="w-16 h-16 rounded-2xl bg-muted flex items-center justify-center">
                  <Users className="w-7 h-7 text-muted-foreground opacity-50" />
                </div>
                <div>
                  <p className="font-medium text-muted-foreground">아직 매칭된 인연이 없어요</p>
                  <p className="text-sm text-muted-foreground/70 mt-1">
                    주선이 성사되면 여기서<br />관계 단계를 기록할 수 있어요
                  </p>
                </div>
              </div>
            ) : (
              <div className="space-y-3">
                {completedItems.map(rel => {
                  const currentStageIdx = STAGE_STEPS.findIndex(s => s.key === rel.stage);

                  // 종결된 인연 (ADR 0051) — 단계바/설문/업데이트 없이 마무리 카드만
                  if (rel.stage === "ENDED") {
                    return (
                      <div key={rel.requestId} className="bg-card rounded-2xl border border-border/60 p-4 space-y-3 text-center">
                        <p className="text-sm font-semibold text-foreground">이번 인연은 여기서 마무리됐어요</p>
                        <p className="text-xs text-muted-foreground leading-relaxed">
                          소중한 만남이었어요.<br />더 잘 어울리는 색을 곧 다시 찾아드릴게요.
                        </p>
                        <button
                          type="button"
                          onClick={() => setActiveChat({
                            requestId: rel.requestId,
                            partnerName: rel.partnerName ?? "상대방",
                            readOnly: true,
                          })}
                          className="w-full rounded-xl border border-border bg-muted/30 hover:bg-muted/60 px-3 py-2.5 text-xs font-medium text-foreground transition-colors flex items-center justify-center gap-1.5"
                        >
                          <MessageCircle className="w-3.5 h-3.5" />
                          대화 기록 보기
                        </button>
                      </div>
                    );
                  }

                  return (
                    <div key={rel.requestId} className="bg-card rounded-2xl border border-border/60 shadow-card/60 p-4 space-y-4">
                      <div className="flex items-center justify-between">
                        <div className="flex items-center gap-2">
                          <CheckCircle2 className="w-4 h-4 text-green-500" />
                          <span className="font-semibold text-sm">매칭 성사</span>
                        </div>
                      </div>

                      {rel.encouragementMessage && (
                        <div className="bg-primary/5 rounded-xl p-3 flex gap-2">
                          <MessageSquare className="w-3.5 h-3.5 text-primary flex-shrink-0 mt-0.5" />
                          <p className="text-sm">{rel.encouragementMessage}</p>
                        </div>
                      )}

                      {/* 인앱 채팅 (ADR 0066) */}
                      <button
                        type="button"
                        onClick={() => setActiveChat({
                          requestId: rel.requestId,
                          partnerName: rel.partnerName ?? "상대방",
                          readOnly: false,
                        })}
                        className="w-full flex items-center justify-between gap-2 px-3.5 py-2.5 rounded-xl border border-primary/30 bg-brand-soft/30 hover:bg-brand-soft/50 transition-colors text-left"
                      >
                        <div className="flex items-center gap-2 min-w-0">
                          <MessageCircle className="w-4 h-4 text-primary flex-shrink-0" />
                          <div className="min-w-0">
                            <p className="text-xs font-semibold text-foreground">인앱 채팅</p>
                            <p className="text-[11px] text-muted-foreground">번호 없이 먼저 대화해보세요</p>
                          </div>
                        </div>
                        <div className="flex items-center gap-1.5 flex-shrink-0">
                          {(rel.unreadCount ?? 0) > 0 && (
                            <span className="min-w-[18px] h-[18px] px-1 rounded-full bg-primary text-primary-foreground text-[10px] font-bold inline-flex items-center justify-center">
                              {rel.unreadCount}
                            </span>
                          )}
                          <ChevronLeft className="w-3.5 h-3.5 text-muted-foreground rotate-180" />
                        </div>
                      </button>

                      {/* 연락처 공유 카드 (ADR 0065) — 성사 후 실제 연락 시작 전 단계에서 노출 */}
                      {(rel.stage === "MATCHED" || rel.stage === "CONTACTS_EXCHANGED") && (rel.partnerKakaoId || rel.partnerPhone) && (
                        // 조화의 정점 — 두 색(골드+로즈)이 이어진 순간. 조화 보조색 적용 (ADR 0073 §2-1c)
                        <div className="rounded-xl border border-[hsl(var(--brand-2)/0.3)] bg-[linear-gradient(135deg,hsl(var(--brand)/0.12),hsl(var(--brand-2)/0.14))] p-3.5 space-y-2.5">
                          <div className="space-y-1">
                            <p className="text-xs font-extrabold bg-[linear-gradient(90deg,hsl(var(--brand-strong)),hsl(var(--brand-2-strong)))] bg-clip-text text-transparent">
                              두 색이 이어졌어요 🎉
                            </p>
                            <div className="flex items-center gap-1.5">
                              <Heart className="w-3.5 h-3.5 text-brand-2-strong" />
                              <p className="text-xs font-semibold text-foreground">
                                {rel.partnerName ? `${rel.partnerName}님의 연락처` : "상대방 연락처"}
                              </p>
                            </div>
                          </div>
                          {rel.partnerKakaoId && (
                            <div className="flex items-center justify-between gap-2 rounded-lg bg-card px-3 py-2">
                              <div className="min-w-0">
                                <p className="text-[11px] text-muted-foreground">카카오톡 ID</p>
                                <p className="text-sm font-medium text-foreground truncate">{rel.partnerKakaoId}</p>
                              </div>
                              <button
                                type="button"
                                onClick={() => copyContact(rel.partnerKakaoId!, "카카오톡 ID")}
                                className="text-xs font-semibold text-primary px-2.5 py-1.5 rounded-lg hover:bg-brand-soft/50 transition-colors flex-shrink-0"
                              >
                                복사
                              </button>
                            </div>
                          )}
                          {rel.partnerPhone && (
                            <div className="flex items-center justify-between gap-2 rounded-lg bg-card px-3 py-2">
                              <div className="min-w-0">
                                <p className="text-[11px] text-muted-foreground">전화번호</p>
                                <p className="text-sm font-medium text-foreground truncate">{rel.partnerPhone}</p>
                              </div>
                              <div className="flex items-center gap-1 flex-shrink-0">
                                <button
                                  type="button"
                                  onClick={() => copyContact(rel.partnerPhone!, "전화번호")}
                                  className="text-xs font-semibold text-primary px-2.5 py-1.5 rounded-lg hover:bg-brand-soft/50 transition-colors"
                                >
                                  복사
                                </button>
                                <a
                                  href={`sms:${rel.partnerPhone.replace(/[^0-9+]/g, "")}`}
                                  className="text-xs font-semibold text-primary px-2.5 py-1.5 rounded-lg hover:bg-brand-soft/50 transition-colors"
                                >
                                  문자
                                </a>
                              </div>
                            </div>
                          )}
                          <p className="text-[11px] text-muted-foreground leading-relaxed">
                            먼저 편하게 연락해보세요. 연락이 닿으면 아래에서 단계를 업데이트할 수 있어요.
                          </p>
                        </div>
                      )}

                      {/* S-002 — 첫 메시지 추천 (초기 단계 MATCHED 에서만 노출) */}
                      {rel.stage === "MATCHED" && (
                        <button
                          type="button"
                          onClick={() => setFirstMessageName(rel.partnerName ?? "상대방")}
                          className="w-full flex items-center justify-between gap-2 px-3.5 py-2.5 rounded-xl border border-primary/30 bg-brand-soft/30 hover:bg-brand-soft/50 transition-colors text-left"
                        >
                          <div className="flex items-center gap-2 min-w-0">
                            <Sparkles className="w-4 h-4 text-primary flex-shrink-0" />
                            <div className="min-w-0">
                              <p className="text-xs font-semibold text-foreground">첫 메시지 어떻게 시작할까요?</p>
                              <p className="text-[11px] text-muted-foreground">추천 메시지 5개 보기</p>
                            </div>
                          </div>
                          <ChevronLeft className="w-3.5 h-3.5 text-muted-foreground rotate-180" />
                        </button>
                      )}

                      {/* 외부 송금 경고 — 주선은 무료 (ADR 0064 무현금 모델) */}
                      {(rel.stage === "MATCHED" || rel.stage === "EARLY") && (
                        <InfoHint summary="주선자에게 송금하지 마세요" title="주선은 무료예요" tone="amber">
                          팔레트 주선은 금전 대가 없는 호의 활동이에요. 주선자가 계좌이체·간편송금·현금 등
                          금전을 요구하면 응하지 말고 신고해주세요. 외부 송금은 사기·분쟁 시 보호받을 수 없어요.
                        </InfoHint>
                      )}

                      {/* Stage bar */}
                      <div>
                        <div className="flex items-start gap-1">
                          {STAGE_STEPS.map((step, idx) => {
                            const isCurrent = idx === currentStageIdx;
                            const isPast = idx < currentStageIdx;
                            return (
                              <div key={step.key} className="flex-1 text-center">
                                {/* 현재 지점은 연두색으로 강조 · 지나온 단계는 charcoal · 남은 단계는 muted */}
                                <div className={`h-1.5 rounded-full mb-1 transition-all ${isCurrent ? "bg-[hsl(var(--ct-green-500))]" : isPast ? "bg-primary" : "bg-muted"}`} />
                                <span className={`text-[10px] leading-tight ${isCurrent ? "text-[hsl(var(--ct-green-700))] font-semibold" : "text-muted-foreground"}`}>
                                  {step.label}
                                </span>
                              </div>
                            );
                          })}
                        </div>
                      </div>

                      {/* 만남 피드백 설문 (ADR 0051) — MET 단계 결정 지점. 답변 따라 종결 여부 결정 */}
                      {rel.stage === "MET" && (
                        rel.myMeetingFeedback ? (
                          <div className="rounded-xl bg-muted/30 px-3.5 py-2.5">
                            <p className="text-[11px] text-muted-foreground mb-0.5">내 만남 후기</p>
                            <p className="text-sm font-medium">
                              {MEETING_INTENT_OPTIONS.find(o => o.value === rel.myMeetingFeedback)?.label}
                            </p>
                            {rel.myMeetingFeedback !== "NOT_FOR_ME" && (
                              <p className="text-[11px] text-muted-foreground mt-1">
                                두 분 다 긍정이면 인연을 계속 이어갈 수 있어요
                              </p>
                            )}
                          </div>
                        ) : (
                          <div className="rounded-xl border border-primary/30 bg-brand-soft/20 p-3.5 space-y-2.5">
                            <div>
                              <p className="text-xs font-semibold text-foreground">만남은 어떠셨어요?</p>
                              <p className="text-[11px] text-muted-foreground mt-0.5">
                                한 분이라도 "인연이 아닌 것 같아요"를 고르면 인연이 마무리돼요.
                              </p>
                            </div>
                            <div className="space-y-1.5">
                              {MEETING_INTENT_OPTIONS.map(opt => (
                                <button
                                  key={opt.value}
                                  disabled={submittingMeeting === rel.requestId}
                                  onClick={() => submitMeetingFeedback(rel.requestId, opt.value)}
                                  className="w-full text-left rounded-xl border border-border bg-card hover:bg-muted/40 px-3.5 py-2.5 text-sm transition-colors disabled:opacity-50"
                                >
                                  {opt.label}
                                </button>
                              ))}
                            </div>
                          </div>
                        )
                      )}

                      {/* Photo feedback */}
                      {(rel.stage === "MET" || rel.stage === "DATING") && (
                        <div>
                          <p className="text-xs text-muted-foreground mb-2">실물 사진 유사도</p>
                          {rel.photoFeedback ? (
                            <div className="bg-muted/30 rounded-xl px-3 py-2 text-sm text-center">
                              {PHOTO_FEEDBACK_OPTIONS.find(o => o.value === rel.photoFeedback)?.emoji}{" "}
                              {PHOTO_FEEDBACK_OPTIONS.find(o => o.value === rel.photoFeedback)?.label}
                            </div>
                          ) : (
                            <div className="grid grid-cols-2 gap-1.5">
                              {PHOTO_FEEDBACK_OPTIONS.map(opt => (
                                <button
                                  key={opt.value}
                                  disabled={submittingFeedback === rel.requestId}
                                  onClick={() => submitPhotoFeedback(rel.requestId, opt.value)}
                                  className="flex items-center gap-1.5 bg-muted/30 hover:bg-muted/60 rounded-xl px-3 py-2 text-xs text-left transition-colors disabled:opacity-50"
                                >
                                  <span>{opt.emoji}</span>
                                  <span>{opt.label}</span>
                                </button>
                              ))}
                            </div>
                          )}
                        </div>
                      )}

                      {/* 주선자에게 후기 (ADR 0050) — 만난 이후 단계에서 노출 */}
                      {(rel.stage === "MET" || rel.stage === "DATING") && (
                        feedbackDone.has(rel.requestId) ? (
                          <p className="text-xs text-center text-muted-foreground py-1">
                            주선자님께 후기를 전달했어요
                          </p>
                        ) : (
                          <button
                            onClick={() => setFeedbackSheetFor(rel.requestId)}
                            className="w-full rounded-xl border border-border bg-muted/30 hover:bg-muted/60 px-3 py-2.5 text-xs font-medium text-foreground transition-colors flex items-center justify-center gap-1.5"
                          >
                            주선자에게 후기 남기기 <span className="text-muted-foreground">(비공개)</span>
                          </button>
                        )
                      )}

                      {/* Stage update — MET 에선 만남 설문에 먼저 답해야 '연애 중'으로 넘어갈 수 있음 */}
                      {rel.stage === "MET" && !rel.myMeetingFeedback ? null : currentStageIdx >= 0 && currentStageIdx < STAGE_STEPS.length - 1 ? (
                        <Button
                          size="sm"
                          variant="outline"
                          className="w-full"
                          disabled={updatingStage !== null}
                          onClick={() => updateRelationshipStage(rel.requestId, STAGE_STEPS[currentStageIdx + 1].key)}
                        >
                          {STAGE_STEPS[currentStageIdx + 1].label}(으)로 업데이트
                        </Button>
                      ) : currentStageIdx === STAGE_STEPS.length - 1 ? (
                        <p className="text-center text-sm text-pink-500 font-medium">행복한 연애 중이에요</p>
                      ) : null}
                    </div>
                  );
                })}
              </div>
            )}
          </>
        )}
      </div>

      {/* S-002 — 첫 메시지 추천 모달 (color는 베이스라인 미연동, 이름은 상대 닉네임 연동) */}
      <FirstMessageSuggestionModal
        myColor={null}
        theirColor={null}
        theirName={firstMessageName ?? "상대방"}
        open={firstMessageName !== null}
        onClose={() => setFirstMessageName(null)}
      />

      {/* ADR 0050 — 만남 후 주선자 사적 후기 시트 */}
      {feedbackSheetFor && (
        <PostMatchFeedbackSheet
          requestId={feedbackSheetFor}
          onClose={() => setFeedbackSheetFor(null)}
          onSubmitted={() => setFeedbackDone(prev => new Set(prev).add(feedbackSheetFor))}
        />
      )}

      {/* 인앱 채팅 오버레이 (ADR 0066) */}
      {activeChat && (
        <div className="fixed inset-0 z-50 flex flex-col bg-background">
          <header className="sticky top-0 z-10 bg-card/95 backdrop-blur border-b border-border pt-safe-top">
            <div className="max-w-2xl mx-auto px-4 h-14 flex items-center gap-2">
              <button
                type="button"
                onClick={() => {
                  setActiveChat(null);
                  fetchData();
                }}
                className="p-1.5 rounded-full hover:bg-muted/50 transition-colors -ml-1"
              >
                <ChevronLeft className="w-5 h-5" />
              </button>
              <h2 className="text-base font-semibold truncate">
                {activeChat.partnerName}님과 채팅
              </h2>
            </div>
          </header>
          <div className="flex-1 max-w-2xl mx-auto w-full overflow-hidden">
            <ChatThread
              requestId={activeChat.requestId}
              partnerName={activeChat.partnerName}
              readOnly={activeChat.readOnly}
              className="h-full"
            />
          </div>
        </div>
      )}
    </div>
  );
}

// ── 요청 상태 타임라인 ────────────────────────────────────────
function RequestTimeline({ request }: { request: MatchRequestWithRole }) {
  type Step = { label: string; sub?: string; state: "done" | "active" | "failed" | "waiting" };

  const steps: Step[] = (() => {
    const { status, myRole, offeredPoints } = request;
    const pts = offeredPoints ?? 0;
    const palli = isPalliMatchmaker(request);
    const mm = matchmakerLabel(request);

    if (myRole === "requester") {
      const step1: Step = palli
        ? { label: "팔리에게 부탁했어요", sub: "상대에게 바로 전달됐어요", state: "done" }
        : { label: "소개 요청 전달", sub: `${mm}님께 전달됐어요`, state: "done" };

      if (status === "PENDING") {
        return [
          step1,
          { label: "주선자 검토 중", sub: "보통 1~2일 내 답변해요", state: "active" },
          { label: "상대방 응답 대기", state: "waiting" },
        ];
      }
      if (status === "REJECTED_BY_MATCHMAKER") {
        return [
          step1,
          { label: "이번엔 인연이 닿지 않았어요", sub: "다음 인연을 찾아볼게요 🌿", state: "failed" },
        ];
      }
      if (status === "EXPIRED") {
        return [
          step1,
          { label: "응답 기한이 지났어요", sub: "물감이 차감됐다면 자동 환불됐어요", state: "failed" },
        ];
      }
      const step2: Step = palli
        ? { label: "팔리가 이어줬어요", state: "done" }
        : {
            label: "주선자가 수락했어요",
            sub: pts > 0 ? `${pts}P가 ${mm}님께 전달됐어요` : undefined,
            state: "done",
          };
      if (status === "MATCHMAKER_APPROVED") {
        return [step1, step2, { label: "상대방 검토 중", sub: "보통 1~3일 내 답변해요", state: "active" }];
      }
      if (status === "REJECTED_BY_TARGET") {
        return [step1, step2, { label: "이번엔 인연이 닿지 않았어요", sub: "다음 인연을 찾아볼게요 🌿", state: "failed" }];
      }
      if (status === "EXPIRED") {
        return [step1, step2, { label: "응답 기한이 지났어요", sub: "물감이 차감됐다면 자동 환불됐어요", state: "failed" }];
      }
      if (status === "COMPLETED") {
        return [step1, step2, { label: "매칭 성사! 🎉", sub: "연락처를 확인해보세요", state: "done" }];
      }
      return [step1, step2];
    }

    // Target(수신자) 뷰 — 훨씬 단순하게
    if (status === "MATCHMAKER_APPROVED") {
      return [
        {
          label: "소개 요청이 도착했어요",
          sub: palli ? "팔리가 연결해드려요" : `${mm}님이 연결해드려요`,
          state: "active",
        },
      ];
    }
    if (status === "COMPLETED") {
      return [{ label: "매칭 성사! 🎉", sub: "연락처를 확인해보세요", state: "done" }];
    }
    if (status === "REJECTED_BY_TARGET") {
      return [{ label: "거절하셨어요", sub: "언제든 마음이 바뀌면 소개를 요청해보세요", state: "failed" }];
    }
    return [{ label: "처리 중", state: "active" }];
  })();

  // 현재 지점(active)은 연두색으로 강조 — 진행 중 단계를 한눈에.
  const dotColor: Record<Step["state"], string> = {
    done: "bg-primary",
    active: "bg-[hsl(var(--ct-green-500))] ring-4 ring-[hsl(var(--ct-green-500)/0.2)]",
    failed: "bg-muted-foreground/30",
    waiting: "bg-muted",
  };
  const labelColor: Record<Step["state"], string> = {
    done: "text-foreground",
    active: "text-[hsl(var(--ct-green-700))] font-semibold",
    failed: "text-muted-foreground",
    waiting: "text-muted-foreground/50",
  };

  return (
    <div className="space-y-0">
      {steps.map((step, i) => (
        <div key={i} className="flex gap-3">
          {/* Dot + connector */}
          <div className="flex flex-col items-center">
            <div className={`w-2.5 h-2.5 rounded-full mt-1 flex-shrink-0 transition-all ${dotColor[step.state]}`} />
            {i < steps.length - 1 && (
              <div className={`w-px flex-1 my-1 ${step.state === "done" ? "bg-primary/30" : "bg-border"}`} style={{ minHeight: 16 }} />
            )}
          </div>
          {/* Content */}
          <div className="pb-3 min-w-0">
            <p className={`text-sm leading-snug ${labelColor[step.state]}`}>{step.label}</p>
            {step.sub && <p className="text-xs text-muted-foreground mt-0.5">{step.sub}</p>}
          </div>
        </div>
      ))}
    </div>
  );
}
