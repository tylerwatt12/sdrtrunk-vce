/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import io.github.dsheirer.database.ActivityDatabasePath;
import java.nio.file.Path;
import java.sql.DriverManager;

/** Populated prior-format fixture passed through the adjacent conversion. */
public final class Format81TestDatabase
{
    private Format81TestDatabase() {}
    public static Path create(Path database) throws Exception
    {
        Format80TestDatabase.create(database);
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity"))
        {
            attach.setString(1, ActivityDatabasePath.forConfiguration(database).toString()); attach.execute();
            connection.setAutoCommit(false);
            new Format80To81DatabaseMigration().migrate(connection);
            DatabaseFormatCatalog.stampForMigration(connection, 81);
            DatabaseFormatCatalog.inspect(connection); connection.commit();
        }
        return database;
    }
}
