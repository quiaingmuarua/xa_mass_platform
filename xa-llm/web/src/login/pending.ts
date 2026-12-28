import { shallowRef } from "vue";
// The anonymous demo applicant can briefly demonstrate approval in the same document.
// No stored secret and no connection to the real transport.
export interface DemoApplication {
  userId: string;
  displayName: string;
  code: string;
  secret: string;
  expiry: string;
}
export const demoApplication = shallowRef<DemoApplication>();
