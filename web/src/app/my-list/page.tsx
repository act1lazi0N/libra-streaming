"use client";

import { useRouter } from "next/navigation";
import { useEffect } from "react";
import { ProfileList } from "@/components/engagement/ProfileList";
import { errorClass, secondaryButtonClass } from "@/components/ui";
import { useProfiles } from "@/lib/session/profile-context";
import { useSession } from "@/lib/session/session-context";

/** The selected profile's watchlist and "not interested" titles. */
export default function MyListPage() {
  const { state } = useSession();
  const { status, reload } = useProfiles();
  const router = useRouter();

  useEffect(() => {
    if (state.status === "anonymous") {
      router.replace("/login");
    }
  }, [state.status, router]);

  return (
    <main data-testid="my-list" className="mx-auto max-w-4xl px-4 py-10 sm:px-6">
      <h1 className="text-3xl font-semibold tracking-tight">Danh sách của tôi</h1>
      <p className="mt-2 text-zinc-400">Mỗi hồ sơ có danh sách riêng.</p>
      {status === "error" ? (
        <div data-testid="my-list-no-profile" className="mt-8 space-y-3">
          <p role="alert" className={errorClass}>
            Không thể tải danh sách hồ sơ.
          </p>
          <button type="button" onClick={reload} className={secondaryButtonClass}>
            Thử lại
          </button>
        </div>
      ) : (
        <Lists />
      )}
    </main>
  );
}

function Lists() {
  return (
    <>
      <ProfileList
        list="watchlist"
        heading="Đã lưu để xem"
        empty="Bạn chưa lưu nội dung nào."
        remove={{ idle: "Bỏ lưu", busy: "Đang bỏ..." }}
        removed="Đã bỏ khỏi danh sách."
      />
      <ProfileList
        list="hidden-titles"
        heading="Không quan tâm"
        note="Những nội dung này không xuất hiện trong gợi ý. Bạn vẫn tìm và xem được chúng."
        empty="Bạn chưa ẩn nội dung nào."
        remove={{ idle: "Hiện lại trong gợi ý", busy: "Đang hiện lại..." }}
        removed="Đã hiện lại trong gợi ý."
      />
    </>
  );
}
