import { useState, useEffect } from "react";
import { ChevronLeft, Users, Check, X, Clock, HeartHandshake } from "lucide-react";
import { Button } from "./ui/button";
import { api } from "../../lib/api/apiClient";
import { toast } from "sonner";
import { InfoHint } from "./InfoHint";

interface NudgePartner {
  userId: string;
  name: string;
  age: number;
  gender: string;
  region: string;
  colorName?: string | null;
  colorHex?: string | null;
  photoUrl?: string | null;
}

interface ReceivedNudge {
  id: string;
  /** 제안한 주선자(공통 지인) 이름 */
  matchmakerName: string;
  partner: NudgePartner;
  message?: string | null;
  status: "PENDING" | "BOTH_ACCEPTED" | "REJECTED" | string;
  /** 내 응답 — null 이면 아직 응답 안 함 */
  myResponse?: boolean | null;
  proposedAt: string;
}

interface ReceivedNudgesScreenProps {
  onBack?: () => void;
  onViewProfile?: (userId: string) => void;
}

function relativeTime(iso: string): string {
  const then = new Date(iso).getTime();
  if (Number.isNaN(then)) return "";
  const diffMin = Math.floor((Date.now() - then) / 60000);
  if (diffMin < 1) return "방금";
  if (diffMin < 60) return `${diffMin}분 전`;
  const diffHour = Math.floor(diffMin / 60);
  if (diffHour < 24) return `${diffHour}시간 전`;
  return `${Math.floor(diffHour / 24)}일 전`;
}

export function ReceivedNudgesScreen({ onBack, onViewProfile }: ReceivedNudgesScreenProps) {
  const [nudges, setNudges] = useState<ReceivedNudge[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [responding, setResponding] = useState<string | null>(null);

  useEffect(() => {
    fetchNudges();
  }, []);

  const fetchNudges = async () => {
    try {
      setIsLoading(true);
      const data = await api.get<{ nudges: ReceivedNudge[] }>("/api/v1/matchmakers/me/nudges/received");
      setNudges(data.nudges ?? []);
    } catch {
      toast.error("연결 제안을 불러오지 못했어요");
      setNudges([]);
    } finally {
      setIsLoading(false);
    }
  };

  const respond = async (nudgeId: string, accept: boolean) => {
    setResponding(nudgeId);
    try {
      const res = await api.post<{ status: string }>(
        `/api/v1/matchmakers/me/nudges/${nudgeId}/respond`,
        { accept }
      );
      // 서버가 계산한 최종 상태를 그대로 반영 (상대가 이미 수락했으면 BOTH_ACCEPTED)
      setNudges((prev) =>
        prev.map((n) => (n.id === nudgeId ? { ...n, status: res.status, myResponse: accept } : n))
      );
      if (!accept) {
        toast.success("괜찮아요 · 제안한 분에게는 누가 사양했는지 알리지 않아요");
      } else if (res.status === "BOTH_ACCEPTED") {
        toast.success("양쪽 모두 좋다고 했어요 🤝");
      } else {
        toast.success("수락했어요 · 상대의 응답을 기다려요");
      }
    } catch (e: any) {
      if (e?.status === 409) {
        toast.error("이미 처리된 제안이에요");
        fetchNudges();
      } else {
        toast.error("응답에 실패했어요 · 잠시 후 다시 시도해주세요");
      }
    } finally {
      setResponding(null);
    }
  };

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
        <div className="max-w-2xl mx-auto px-5 h-16 flex items-center gap-2">
          {onBack && (
            <button
              onClick={onBack}
              className="p-1.5 rounded-full hover:bg-muted/50 transition-colors -ml-1.5"
              aria-label="뒤로"
            >
              <ChevronLeft className="w-5 h-5" />
            </button>
          )}
          <h1 className="font-semibold">받은 연결 제안</h1>
          <div className="ml-auto">
            <InfoHint title="연결 제안이 뭔가요?" tone="primary">
              공통 지인이 두 사람이 잘 맞을 것 같다고 판단해 보낸 제안이에요. 양쪽 모두 좋다고 하면
              소개로 이어져요. 사양해도 상대에게는 알리지 않아요.
            </InfoHint>
          </div>
        </div>
      </header>

      <div className="max-w-2xl mx-auto px-5 pt-5 space-y-3">
        {nudges.length === 0 ? (
          <div className="bg-card rounded-2xl border border-border/60 px-6 py-12 text-center space-y-2">
            <HeartHandshake className="w-8 h-8 text-muted-foreground mx-auto" />
            <p className="text-sm font-semibold text-foreground">아직 받은 제안이 없어요</p>
            <p className="text-xs text-muted-foreground leading-relaxed">
              지인이 나와 잘 맞을 것 같은 사람을 찾으면 여기로 도착해요
            </p>
          </div>
        ) : (
          nudges.map((n) => {
            const canRespond = n.status === "PENDING" && n.myResponse == null;
            const waitingForPartner = n.status === "PENDING" && n.myResponse === true;
            return (
              <div
                key={n.id}
                className={`bg-card rounded-2xl border overflow-hidden ${
                  canRespond ? "border-primary/40 shadow-sm shadow-primary/10" : "border-border/60"
                }`}
              >
                {canRespond && (
                  <div className="bg-primary/5 px-4 py-2 border-b border-primary/15 flex items-center gap-1.5">
                    <Users className="w-3.5 h-3.5 text-primary" />
                    <span className="text-xs font-semibold text-primary">응답을 기다리고 있어요</span>
                  </div>
                )}

                <div className="p-4 space-y-3">
                  <div className="flex items-center justify-between gap-2">
                    <p className="text-xs text-muted-foreground">
                      <span className="font-semibold text-foreground">{n.matchmakerName}</span>님의 제안
                    </p>
                    <span className="text-[11px] text-muted-foreground">{relativeTime(n.proposedAt)}</span>
                  </div>

                  {/* 상대 카드 — 탭하면 프로필 */}
                  <button
                    type="button"
                    onClick={() => onViewProfile?.(n.partner.userId)}
                    className="w-full flex items-center gap-3 text-left rounded-xl bg-secondary px-3.5 py-3 hover:bg-secondary/70 transition-colors"
                  >
                    {n.partner.photoUrl ? (
                      <img
                        src={n.partner.photoUrl}
                        alt=""
                        className="w-11 h-11 rounded-full object-cover flex-shrink-0"
                      />
                    ) : (
                      <div
                        className="w-11 h-11 rounded-full flex items-center justify-center flex-shrink-0"
                        style={{ backgroundColor: n.partner.colorHex ?? "hsl(var(--muted))" }}
                      >
                        <Users className="w-4 h-4 text-white" />
                      </div>
                    )}
                    <div className="min-w-0">
                      <p className="font-semibold text-sm truncate">
                        {n.partner.name}
                        {n.partner.age > 0 && (
                          <span className="ml-1.5 font-normal text-muted-foreground">{n.partner.age}</span>
                        )}
                      </p>
                      <p className="text-xs text-muted-foreground truncate">
                        {[n.partner.region, n.partner.colorName].filter(Boolean).join(" · ")}
                      </p>
                    </div>
                  </button>

                  {n.message && (
                    <p className="text-sm text-foreground leading-relaxed bg-brand-soft/40 rounded-xl px-3.5 py-2.5">
                      “{n.message}”
                    </p>
                  )}

                  {canRespond && (
                    <div className="flex gap-2.5 pt-1">
                      <Button
                        variant="outline"
                        className="flex-1 gap-1.5"
                        disabled={responding === n.id}
                        onClick={() => respond(n.id, false)}
                      >
                        <X className="w-4 h-4" />
                        괜찮아요
                      </Button>
                      <Button
                        className="flex-1 gap-1.5"
                        disabled={responding === n.id}
                        onClick={() => respond(n.id, true)}
                      >
                        <Check className="w-4 h-4" />
                        좋아요
                      </Button>
                    </div>
                  )}

                  {waitingForPartner && (
                    <div className="flex items-center gap-1.5 text-xs text-muted-foreground">
                      <Clock className="w-3.5 h-3.5" />
                      수락했어요 · 상대의 응답을 기다려요
                    </div>
                  )}

                  {n.status === "BOTH_ACCEPTED" && (
                    <div className="flex items-center gap-1.5 text-xs font-semibold text-[hsl(var(--state-success))]">
                      <Check className="w-3.5 h-3.5" />
                      양쪽 모두 좋다고 했어요
                    </div>
                  )}

                  {n.status === "REJECTED" && (
                    <div className="text-xs text-muted-foreground">
                      이번엔 이어지지 않았어요
                    </div>
                  )}
                </div>
              </div>
            );
          })
        )}
      </div>
    </div>
  );
}
