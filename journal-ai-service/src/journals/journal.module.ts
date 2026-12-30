import { Module } from "@nestjs/common";
import type { DynamicModule } from "@nestjs/common";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import { ENCRYPTION, STORE } from "./journal.types.js";
import { JournalEncryption } from "./journal.encryption.js";
import { MongoJournalStore } from "./journal.repository.js";
import { JournalService } from "./journal.service.js";
import { JournalController } from "./journal.controller.js";

export const registerJournalModule = (
  configuration: Configuration,
): DynamicModule => ({
  module: JournalModule,
  controllers: [JournalController],
  providers: [
    JournalService,
    {
      provide: ENCRYPTION,
      useFactory: () => new JournalEncryption(configuration),
    },
    { provide: STORE, useFactory: () => new MongoJournalStore(configuration) },
  ],
});

@Module({})
export class JournalModule {
  readonly moduleName = "journal";
}
