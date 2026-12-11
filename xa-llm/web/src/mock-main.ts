import { createApp } from "vue";
import ChatPage from "./ChatPage.vue";
import { createChatMock } from "./mock";
import { chatSessionKey, createChatSession } from "./session";
import "@/styles/index.css";

const mock = createChatMock();
const session = createChatSession(mock.source);
const app = createApp(ChatPage, { mock: mock.controls });
app.provide(chatSessionKey, session);
app.onUnmount(session.dispose);
app.mount("#app");
