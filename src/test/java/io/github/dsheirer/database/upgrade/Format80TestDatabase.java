/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import io.github.dsheirer.database.ActivityDatabasePath;
import java.nio.file.Path;
import java.sql.DriverManager;

/** Populated format-80 fixture traverses the frozen format-79 source through its one adjacent conversion. */
public final class Format80TestDatabase
{
    private Format80TestDatabase() {}
    public static Path create(Path database) throws Exception
    {
        Format79TestDatabase.create(database);
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity"))
        {
            attach.setString(1, ActivityDatabasePath.forConfiguration(database).toString()); attach.execute();
            connection.setAutoCommit(false);
            new Format79To80DatabaseMigration().migrate(connection);
            DatabaseFormatCatalog.stampForMigration(connection, 80);
            DatabaseFormatCatalog.inspect(connection); connection.commit();
        }
        return database;
    }
}
