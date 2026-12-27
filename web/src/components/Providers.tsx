"use client";

import type { ReactNode } from "react";
import { EngagementProvider } from "@/lib/engagement/engagement-context";
import { ProfileProvider } from "@/lib/session/profile-context";
import { SessionProvider } from "@/lib/session/session-context";

export function Providers({ children }: { children: ReactNode }) {
  return (
    <SessionProvider>
      <ProfileProvider>
        <EngagementProvider>{children}</EngagementProvider>
      </ProfileProvider>
    </SessionProvider>
  );
}
