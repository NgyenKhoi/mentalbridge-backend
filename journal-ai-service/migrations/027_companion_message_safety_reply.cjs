const voiceChannel = require("./024_companion_voice_message_channel.cjs");

const conversationCollection = "ai_companion_conversations";

// An assistant reply written on a server-selected SAFETY turn carries
// safetyReply true so clients can show the help-now action under it.
const conversationValidator = structuredClone(
  voiceChannel.conversationValidator,
);
conversationValidator.$jsonSchema.properties.messages.items.properties.safetyReply =
  { enum: [true] };

module.exports = {
  conversationValidator,
  async up(db) {
    await db.command({
      collMod: conversationCollection,
      validator: conversationValidator,
      validationLevel: "strict",
      validationAction: "error",
    });
  },
  async down(db) {
    const safetyStored = await db
      .collection(conversationCollection)
      .countDocuments({ "messages.safetyReply": { $exists: true } });
    if (safetyStored > 0)
      throw new Error(
        "Cannot remove message safetyReply after safety replies have been written",
      );
    await db.command({
      collMod: conversationCollection,
      validator: voiceChannel.conversationValidator,
      validationLevel: "strict",
      validationAction: "error",
    });
  },
};
